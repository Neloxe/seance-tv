package tv.seance.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.seance.Layer
import tv.seance.Pairing
import tv.seance.Updates
import tv.seance.core.HomeDevice
import tv.seance.core.HomeMember
import tv.seance.core.HomeRequest
import tv.seance.core.HomeState
import tv.seance.core.HomeStatus
import tv.seance.core.LibraryStatus
import tv.seance.core.SeanceError
import tv.seance.core.SourceTitles
import tv.seance.message

/** Écran ouvert : la demande, les appareils et les accès se tiennent à jour. */
private const val WATCH = 5000L
private const val MAX_DEVICES = 20
private val Velvet = Color(0xFF9C3B33)
private val VelvetDark = Color(0xFF35181A)
private val Wood = Color(0xFF1B1214)

/** Un rang : largeur d'un dossier, intervalle, haut du dossier au centre, bas, part de lumière reçue de l'écran. */
private class SeatRow(val width: Float, val step: Float, val top: Float, val bottom: Float, val light: Float)
private val ROWS = listOf(SeatRow(44f, 51f, 366f, 440f, 0.62f), SeatRow(60f, 69f, 404f, 500f, 0.8f), SeatRow(84f, 96f, 456f, 560f, 1f))

/** Un fauteuil vu de dos : le dossier large, l'appuie-tête plus étroit, la couture, et l'écran qui éclaire le haut. */
private fun DrawScope.seat(x: Float, y: Float, row: SeatRow, mine: Boolean) {
    val w = row.width
    val (base, deep) = if (mine) Lamp to Color(0xFF8A5526) else lerp(Night, Velvet, row.light) to lerp(Night, VelvetDark, row.light)
    val paint = Brush.verticalGradient(listOf(base, deep), y, y + w * 1.05f)
    // Accoudoirs, partagés avec les voisins.
    val arm = row.step - w + w * 0.12f
    for (side in listOf(-1, 1)) drawRoundRect(Wood, Offset(x + side * row.step / 2 - arm / 2, y + w * 0.56f), Size(arm, w * 1.2f), CornerRadius(arm * 0.4f))
    drawRoundRect(paint, Offset(x - w / 2, y + w * 0.17f), Size(w, row.bottom - y + 40f), CornerRadius(w * 0.17f))
    val head = Path().apply {
        addRoundRect(RoundRect(x - w * 0.33f, y, x + w * 0.33f, y + w * 0.36f, CornerRadius(w * 0.12f)))
    }
    drawPath(head, paint)
    // Pli entre l'appuie-tête et le dossier, puis coutures du velours.
    val fold = Color.Black.copy(alpha = 0.28f)
    drawLine(fold, Offset(x - w * 0.29f, y + w * 0.37f), Offset(x + w * 0.29f, y + w * 0.37f), w * 0.025f, StrokeCap.Round)
    for (side in listOf(-1, 1)) drawLine(fold, Offset(x + side * w * 0.3f, y + w * 0.44f), Offset(x + side * w * 0.3f, y + w * 1.3f), w * 0.018f, StrokeCap.Round)
    // Lumière de l'écran sur les arêtes hautes.
    val edge = if (mine) Color(0xFFFFE6C6) else Lamp.copy(alpha = 0.75f * row.light)
    drawLine(edge, Offset(x - w * 0.22f, y + w * 0.012f), Offset(x + w * 0.22f, y + w * 0.012f), w * 0.03f, StrokeCap.Round)
    for (side in listOf(-1, 1)) drawLine(edge.copy(alpha = edge.alpha * 0.6f), Offset(x + side * w * 0.355f, y + w * 0.185f), Offset(x + side * w * 0.42f, y + w * 0.195f), w * 0.025f, StrokeCap.Round)
}

/** La salle, vue de votre fauteuil : l'écran dit où vous en êtes, et porte le code à scanner. */
@Composable
private fun Room(yours: Boolean, line: String, url: String?) = Box(Modifier.width(420.dp).fillMaxHeight()) {
    Canvas(Modifier.fillMaxSize()) {
        scale(density, density, Offset.Zero) {
            // La lueur de l'écran, qui descend jusqu'aux premiers rangs.
            drawRect(Brush.radialGradient(listOf(Lamp.copy(alpha = 0.3f), Color.Transparent), Offset(210f, 340f), 165f), Offset(0f, 120f), Size(420f, 420f))
            // L'écran du logo, puis trois rangs décalés.
            drawPath(Path().apply {
                moveTo(12f, 62f); quadraticTo(9f, 44f, 27f, 44f); lineTo(393f, 44f); quadraticTo(411f, 44f, 408f, 62f)
                lineTo(381f, 312f); quadraticTo(379f, 328f, 362f, 328f); lineTo(58f, 328f); quadraticTo(41f, 328f, 39f, 312f); close()
            }, Lamp)
            clipRect(0f, 330f, 460f, 540f) {
                ROWS.forEachIndexed { r, row ->
                    // Six, cinq puis quatre fauteuils, tous entiers, entre deux allées.
                    for (k in 0 until 6 - r) {
                        val place = k - (5 - r) / 2f
                        // Les rangs s'arrondissent autour de l'écran.
                        seat(210f + place * row.step, row.top - place * place * 0.9f, row, yours && r == 1 && k == 2)
                    }
                    // Chaque rang plonge dans l'ombre de celui de devant.
                    if (r < 2) drawRect(Brush.verticalGradient(listOf(Color.Transparent, Night.copy(alpha = 0.7f)), row.top + row.width * 0.7f, ROWS[r + 1].top + 26f), Offset(0f, row.top + row.width * 0.5f), Size(460f, 200f))
                }
                // Le bas se perd dans le noir.
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Night.copy(alpha = 0.75f)), 470f, 540f), Offset(0f, 470f), Size(460f, 70f))
            }
        }
    }
    Column(Modifier.fillMaxSize().padding(start = 40.dp, end = 40.dp, top = 58.dp).height(256.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        if (url == null) Box(Modifier.fillMaxSize().padding(bottom = 220.dp), Alignment.Center) { T(line, Type.hero, color = LampInk, align = TextAlign.Center) }
        else {
            T(line, Type.heading, color = LampInk, lines = 1, align = TextAlign.Center)
            Image(remember(url) { qr(url).asImageBitmap() }, "Code à scanner", Modifier.size(188.dp).background(Ink, RoundedCornerShape(12.dp)).padding(6.dp), filterQuality = FilterQuality.None)
            T(url.removePrefix("http://"), Type.strong, color = LampInk, lines = 1)
        }
    }
}

private fun lacking(app: tv.seance.SeanceApp, library: LibraryStatus?): Pair<Boolean, Boolean> =
    (library?.sources.isNullOrEmpty() && library?.activity == null) to (app.settings.tmdbKey == null)

/** Relié, mais il manque encore de quoi remplir la télé. */
private fun isEmpty(app: tv.seance.SeanceApp, status: HomeStatus?): Boolean =
    status?.state == HomeState.ON && status.syncedAt != null && !status.busy && lacking(app, app.library.status.value).let { it.first || it.second }

/** Ce que le téléphone affiche : toujours la même étape que la télé. */
fun doorStep(app: tv.seance.SeanceApp): Pairing.Step {
    val lack = lacking(app, app.library.status.value)
    return if (!app.foyer.enabled || app.door.alone || isEmpty(app, app.foyer.status.value)) Pairing.Step.Source(lack.first, lack.second) else Pairing.Step.Door
}

/** Entrée : l'adresse e-mail d'abord. Au téléphone par QR code, ou à la télécommande. `first` : tout premier écran, rien d'autre à montrer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DoorScreen(first: Boolean, shared: Pairing? = null) {
    val app = LocalApp.current
    val state = app.state
    val door = app.door
    val status = app.foyer.status.collectAsState().value ?: return Waiting()
    val library by app.library.status.collectAsState()
    val (noSource, noKey) = lacking(app, library)
    val empty = isEmpty(app, status)
    val pairing = shared ?: rememberPairing({ doorStep(app) }) { }
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(status.state) { typing = false }
    LaunchedEffect(status.state) {
        while (status.state == HomeState.WAITING || status.state == HomeState.FULL || status.state == HomeState.ON) {
            delay(WATCH)
            app.foyer.refresh()
        }
    }
    val memory = remember(status.state, door.sent, typing, empty) { Memory() }
    CompositionLocalProvider(LocalMemory provides memory) {
        if (typing && empty) return@CompositionLocalProvider TypeForm(noSource, noKey, { typing = false }) {}
        if (typing) return@CompositionLocalProvider key(door.sent) {
            if (door.sent) TypeOne("Code reçu à ${door.email}", "Entrer", KeyboardType.Number, { typing = false }) { door.verify(it) }
            else TypeOne("Votre adresse e-mail", "Continuer", KeyboardType.Email, { typing = false }) {
                door.send(it)
                // Un code est parti : le clavier reste pour le recopier.
                typing = door.sent
            }
        }
        val place = door.email
        val (title, text) = when {
            empty && status.failed.isNotEmpty() -> "Presque prêt" to "${status.failed.first().first} n’a pas pu être reçue. ${message(status.failed.first().second)}"
            empty && noSource && status.sharedSources > 0 || empty && !noSource && status.sharedKey == true -> "Presque prêt" to (status.error?.let(::message) ?: "Le foyer a de quoi remplir cette télé.")
            empty && status.admin -> "Votre foyer est neuf" to "Ajoutez ${if (!noKey) "une source" else if (!noSource) "une clé TMDB" else "une source et une clé TMDB"} : tous vos appareils ${if (noKey && noSource) "les" else "la"} recevront."
            empty -> "Le foyer est encore vide" to "Son administrateur n’a pas encore ajouté ${if (noSource) "de source" else "de clé TMDB"}. Elle arrivera ici toute seule."
            status.state == HomeState.ON -> "Vous êtes entré" to "Vos films et vos séries arrivent."
            status.state == HomeState.FULL -> "Toutes les places sont prises" to "$place a droit à ${plural(status.limit, "appareil")}. Déconnectez-en un pour utiliser cette télé."
            door.sent -> "Votre code est parti" to "Tapez sur votre téléphone le code à 6 chiffres envoyé à $place."
            status.state == HomeState.WAITING -> "Votre place est demandée" to "$place attend l’accord de l’administrateur du foyer. Cet écran avancera tout seul."
            status.state == HomeState.REFUSED -> "Accès refusé" to "L’administrateur du foyer a refusé $place."
            status.state == HomeState.ACCEPTED -> "Votre place est prête" to "Recevez un code à $place pour entrer."
            status.state == HomeState.EXPIRED -> "Votre connexion a expiré" to "Recevez un nouveau code à $place, et tout reprend."
            first -> "Les films du moment, réunis chez vous" to "Scannez le code avec votre téléphone pour commencer."
            else -> "Rejoindre un foyer" to "Recevez les films et les séries d’un proche. Scannez le code, puis entrez votre e-mail."
        }
        val line = when {
            empty -> "À remplir au téléphone"
            status.state == HomeState.ON -> "Installez-vous"
            door.sent -> "Le code est dans vos e-mails"
            status.state == HomeState.ACCEPTED || status.state == HomeState.EXPIRED -> "Votre place est prête"
            status.state == HomeState.WAITING -> "Votre place\nest demandée"
            status.state == HomeState.FULL -> "Complet"
            status.state == HomeState.REFUSED -> "Une autre fois"
            else -> "Bonsoir"
        }
        val scans = empty || door.sent || status.state == HomeState.OUT
        Row(Modifier.fillMaxSize().padding(start = 64.dp, end = 32.dp), Arrangement.spacedBy(40.dp), Alignment.CenterVertically) {
            key(memory) { Column(Modifier.weight(1f)) {
                if (first) T("Séance", Type.heading, Modifier.padding(bottom = 10.dp), Lamp)
                T(title, Type.hero)
                T(text, modifier = Modifier.padding(top = 12.dp, bottom = 22.dp), color = Muted)
                if (!empty && status.error != null && status.state != HomeState.EXPIRED) T(message(status.error!!), Type.strong, Modifier.padding(bottom = 16.dp), Lamp)
                if (status.state == HomeState.FULL) LazyColumn(Modifier.weight(1f, false).widthIn(max = 460.dp).padding(bottom = 14.dp)) {
                    items(status.devices, { it.id }) { device ->
                        Choice("Déconnecter ${named(device)}", { state.attempt { app.foyer.disconnect(device.id) } }, "Vu le ${formatMoment(device.seen)}", icon = Icon.CLOSE, initial = device == status.devices.first())
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val back = { state.attempt { door.back() }; Unit }
                    val ready = status.state == HomeState.ACCEPTED || status.state == HomeState.EXPIRED
                    when {
                        empty -> {
                            Button(if (noKey && noSource) "Les entrer ici" else "L’entrer ici", { typing = true }, initial = true)
                            if (status.sharedSources > 0 || status.sharedKey == true) Button("Demander au foyer", { app.scope.launch { app.foyer.refresh(true) } }, icon = Icon.RESTART)
                            Button("Quitter le foyer", back)
                        }
                        status.state == HomeState.ON -> Hall(64.dp, scene = Scenes.arriving)
                        door.sent -> {
                            Button("Entrer le code ici", { typing = true }, initial = true)
                            Button("Changer d’adresse", back)
                        }
                        ready -> {
                            Button("Recevoir un code", { state.attempt { door.send(place) } }, primary = true, initial = true)
                            Button(if (status.state == HomeState.EXPIRED) "Quitter le foyer" else "Changer d’adresse", back)
                        }
                        status.state == HomeState.OUT -> Button("Entrer mon e-mail ici", { typing = true }, initial = true)
                        // Complet : l'appareil à déconnecter passe d'abord, dès que la liste arrive.
                        else -> Button("Changer d’adresse", back, initial = status.state != HomeState.FULL || status.error != null)
                    }
                    if (first && status.state != HomeState.ON && !door.sent) Button("Utiliser mon propre abonnement", { door.alone = true })
                    if (first) UpdateButton()
                }
            } }
            Room(status.state == HomeState.ON || door.sent || status.state == HomeState.ACCEPTED, line, pairing?.url?.takeIf { scans })
        }
    }
}

/** Une nouvelle version s'installe aussi depuis les écrans d'entrée. */
@Composable
fun UpdateButton() {
    val updates = LocalApp.current.updates
    val step = updates.step
    if (step is Updates.Step.Ready) Button("Passer à Séance ${step.release.name}", updates::install, icon = Icon.RESTART)
    else if (step is Updates.Step.Installing) T("Installation de Séance ${step.release.name}…", Type.strong, Modifier.padding(top = 11.dp), Muted)
}

/** Un seul champ, au clavier de la télé. */
@Composable
private fun TypeOne(label: String, action: String, type: KeyboardType, onBack: () -> Unit, onSend: suspend (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(onBack = onBack)
    // Placé haut : le clavier de la télé couvre la moitié basse.
    Column(Modifier.padding(start = 200.dp, end = 200.dp, top = EdgeY + 10.dp), Arrangement.spacedBy(12.dp)) {
        Field(label, value, type, initial = true) { value = it }
        error?.let { T(it, Type.strong, color = Lamp) }
        Button(if (busy) "Un instant…" else action, {
            if (!busy) scope.launch {
                busy = true
                error = null
                try {
                    onSend(value)
                } catch (failure: SeanceError) {
                    error = message(failure)
                } finally {
                    busy = false
                }
            }
        }, primary = true)
    }
}

private fun named(device: HomeDevice): String = device.name.ifEmpty { if (device.platform == "tv") "Télé" else "Mac" }
private fun crowd(member: HomeMember): String =
    "${member.devices.size} sur ${plural(member.limit, "appareil")}" + if (member.devices.isEmpty()) "" else " : ${member.devices.joinToString(", ", transform = ::named)}"

private sealed interface Pane {
    class Request(val request: HomeRequest) : Pane
    class Member(val email: String) : Pane
    class Device(val device: HomeDevice) : Pane
    data object Invite : Pane
    data object Leave : Pane
}

/** Le foyer : ce qu'il fournit, qui y a accès. Tant que la télé n'est pas reliée, l'écran d'entrée. */
@Composable
fun HouseholdScreen() {
    val app = LocalApp.current
    val status = app.foyer.status.collectAsState().value ?: return Waiting()
    val library by app.library.status.collectAsState()
    if (status.state != HomeState.ON) return DoorScreen(false)
    val active = LocalActive.current
    LaunchedEffect(active) {
        while (active) {
            app.foyer.refresh()
            delay(WATCH)
        }
    }
    var titles by remember { mutableStateOf<List<SourceTitles>>(emptyList()) }
    LaunchedEffect(status.syncedAt, status.managed) { titles = app.library.shelf.read { sourceTitles() } }
    var panel by remember { mutableStateOf<Pane?>(null) }
    val (given, own) = library?.sources.orEmpty().partition { it.id in status.managed }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Start - 14.dp, end = Edge, top = EdgeY, bottom = 60.dp)) {
            item {
                Column(Modifier.widthIn(max = 640.dp).padding(start = 14.dp, bottom = 22.dp)) {
                    T("Mon foyer", Type.hero)
                    T(
                        if (status.admin) "Vous ajoutez les sources une seule fois, et chaque appareil relié les reçoit tout seul." else "Son administrateur ajoute les sources, et cette télé les reçoit toute seule.",
                        modifier = Modifier.padding(top = 8.dp), color = Muted
                    )
                    T("Télé reliée avec ${status.email}${if (status.admin) ", l’adresse de l’administrateur" else ""}.", Type.small, Modifier.padding(top = 6.dp), Muted)
                    status.error?.let { T(message(it), Type.strong, Modifier.padding(top = 10.dp), Lamp) }
                }
            }
            if (status.requests.isNotEmpty()) item("demandes") {
                Group("Demandes d’accès") { status.requests.forEachIndexed { i, r -> key(r.email) { Choice(r.email, { panel = Pane.Request(r) }, "Demandé le ${formatMoment(r.at)}. OK pour répondre.", icon = Icon.PLUS, initial = i == 0) } } }
            }
            item("apport") {
                Group(if (status.admin) "Ce que le foyer fournit" else "Ce que le foyer vous fournit") {
                    Choice("Actualiser", { app.scope.launch { app.foyer.refresh(true) } }, status.syncedAt?.let { "À jour, vérifié le ${formatMoment(it)}" } ?: "Vérification…", icon = Icon.RESTART, initial = status.requests.isEmpty())
                    given.forEach { source ->
                        val t = titles.firstOrNull { it.id == source.id }
                        Fact(source.name, if (t == null) "Films et séries" else "${plural(t.movies, "film")} et ${plural(t.series, "série")}, liste relue le ${formatMoment(source.importedAt)}")
                    }
                    status.failed.forEach { (name, failure) -> Fact(name, "Pas encore reçue ici. ${message(failure)}") }
                    if (status.sharedSources == 0) Fact("Aucune source pour l’instant", "C’est elle qui apporte les films et les séries.")
                    Fact(if (status.sharedKey == true) "La clé TMDB" else "Pas encore de clé TMDB", "Elle sert à afficher les affiches, les résumés et les bandes-annonces.")
                    T("Les vidéos ne passent pas par le foyer : elles viennent directement du fournisseur.", Type.small, Modifier.padding(start = 14.dp, top = 6.dp), Muted)
                }
            }
            if (status.admin) item("personnes") {
                Group("Personnes") {
                    status.members.forEach { m -> key(m.email) { Choice(if (m.email == status.email) "${m.email}, vous" else m.email, { panel = Pane.Member(m.email) }, crowd(m), icon = Icon.SETTINGS) } }
                    Choice("Inviter une adresse e-mail", { panel = Pane.Invite }, icon = Icon.PLUS)
                }
            } else item {
                Group("Vos appareils, ${status.devices.size} sur ${status.limit}") {
                    status.devices.forEach { d ->
                        if (d.here) Fact(named(d), "Cette télé") else key(d.id) { Choice(named(d), { panel = Pane.Device(d) }, "Vu le ${formatMoment(d.seen)}", icon = Icon.TRAILER) }
                    }
                }
            }
            item {
                Group("Ce qui n’est pas partagé") {
                    Fact("Ce que vous regardez", "Vos reprises, Ma liste, vos avis et vos univers restent sur cette télé.")
                    if (own.isNotEmpty()) Fact(own.joinToString(", ") { it.name }, "Seulement sur cette télé, sans passer par le foyer.")
                    T(if (status.admin) "Vous voyez l’adresse de chaque personne, le nom de ses appareils et leur dernier passage. Rien d’autre." else "L’administrateur voit votre adresse, le nom de vos appareils et leur dernier passage. Rien d’autre.", Type.small, Modifier.padding(start = 14.dp, top = 6.dp, bottom = 10.dp), Muted)
                    Choice("Quitter le foyer", { panel = Pane.Leave }, icon = Icon.CLOSE)
                }
            }
        }
        Aside(panel != null) { panel?.let { HomePanel(it, status) { panel = null } } }
    }
}

/** À lire seulement. La télécommande s'y arrête quand même, sinon une longue liste ne défilerait pas. */
@Composable
private fun Fact(title: String, detail: String) = Tile({}, Modifier.fillMaxWidth(), corner = 10.dp, ring = Color.Transparent) { focused ->
    Column(Modifier.fillMaxWidth().background(if (focused) Panel else Color.Transparent).padding(horizontal = 14.dp, vertical = 9.dp)) {
        T(title, Type.strong, lines = 1)
        T(detail, Type.small, color = Muted)
    }
}

@Composable
private fun HomePanel(panel: Pane, status: HomeStatus, close: () -> Unit) {
    val app = LocalApp.current
    val state = app.state
    fun act(after: String, action: suspend () -> Unit) {
        state.attempt {
            action()
            state.say(after)
        }
        close()
    }
    when (panel) {
        is Pane.Request -> SidePanel("Accepter ${panel.request.email} ?", close) {
            var limit by remember { mutableIntStateOf(2) }
            T("Seulement si vous reconnaissez cette adresse : elle recevra la clé TMDB et les sources du foyer.", modifier = Modifier.padding(bottom = 16.dp), color = Muted)
            Stepper(limit) { limit = it }
            Choice("Accepter", { act("${panel.request.email} a maintenant accès") { app.foyer.invite(panel.request.email, limit) } }, icon = Icon.CHECK, initial = true)
            Choice("Refuser", { act("Demande refusée") { app.foyer.refuse(panel.request.email) } }, icon = Icon.CLOSE)
        }
        is Pane.Device -> SidePanel(named(panel.device), close) {
            T("Le foyer quittera cet appareil à sa prochaine connexion, et sa place se libère.", modifier = Modifier.padding(bottom = 14.dp), color = Muted)
            Choice("Garder", close, icon = Icon.CHECK, initial = true)
            Choice("Déconnecter", { act("Appareil déconnecté") { app.foyer.disconnect(panel.device.id) } }, icon = Icon.CLOSE)
        }
        Pane.Leave -> SidePanel("Quitter le foyer ?", close) {
            T(
                if (status.admin) "La clé et les sources restent sur cette télé et dans le foyer, et les autres appareils restent reliés." else "La clé TMDB et les sources du foyer quitteront cette télé. Vos reprises et vos avis sont gardés.",
                modifier = Modifier.padding(bottom = 14.dp), color = Muted
            )
            Choice("Rester", close, icon = Icon.CHECK, initial = true)
            Choice("Quitter", { act("La télé a quitté le foyer") { app.foyer.signOut() }; state.pop() }, icon = Icon.CLOSE)
        }
        Pane.Invite -> SidePanel("Inviter une adresse", close) {
            var email by remember { mutableStateOf("") }
            var limit by remember { mutableIntStateOf(2) }
            Field("Adresse e-mail", email, KeyboardType.Email, initial = true) { email = it }
            Box(Modifier.padding(top = 14.dp)) { Stepper(limit) { limit = it } }
            Choice("Inviter", {
                if (!email.contains('@')) state.say("Il manque l’adresse e-mail") else act("${email.trim()} a maintenant accès") { app.foyer.invite(email, limit) }
            }, icon = Icon.CHECK)
            T("Aucun e-mail n’est envoyé : prévenez la personne, elle n’a qu’à saisir cette adresse au premier écran de Séance.", Type.small, Modifier.padding(top = 10.dp), Muted)
        }
        is Pane.Member -> {
            val member = status.members.firstOrNull { it.email == panel.email } ?: return LaunchedEffect(Unit) { close() }
            MemberPanel(member, close, ::act)
        }
    }
}

@Composable
private fun MemberPanel(member: HomeMember, close: () -> Unit, act: (String, suspend () -> Unit) -> Unit) {
    val app = LocalApp.current
    /** Nombre choisi, pas encore enregistré. */
    var draft by remember { mutableStateOf<Int?>(null) }
    var sure by remember { mutableStateOf(false) }
    val now by rememberUpdatedState(draft)
    val devices by rememberUpdatedState(member.devices.size)
    // Plusieurs appuis de suite ne font qu'un enregistrement. En dessous du nombre d'appareils reliés, on demande d'abord.
    LaunchedEffect(draft) {
        val value = draft ?: return@LaunchedEffect
        if (value < devices) return@LaunchedEffect
        delay(600)
        app.state.attempt { app.foyer.invite(member.email, value) }.join()
        if (draft == value) draft = null
    }
    // Volet refermé juste après l'appui : le choix compte quand même.
    DisposableEffect(Unit) { onDispose { now?.let { if (it >= devices) app.state.attempt { app.foyer.invite(member.email, it) } } } }
    CompositionLocalProvider(LocalMemory provides remember(sure) { Memory() }) {
        SidePanel(if (sure) "Retirer l’accès ?" else member.email, close) {
            if (sure) {
                T("La clé et les sources du foyer quitteront ses appareils à leur prochaine connexion. Pour une coupure certaine, changez aussi le mot de passe des sources.", modifier = Modifier.padding(bottom = 14.dp), color = Muted)
                key(sure) { Choice("Garder", close, icon = Icon.CHECK, initial = true) }
                Choice("Retirer l’accès", { act("${member.email} n’a plus accès") { app.foyer.exclude(member.email) } }, icon = Icon.CLOSE)
                return@SidePanel
            }
            val value = draft ?: member.limit
            Stepper(value, initial = true) { draft = it }
            val extra = member.devices.size - value
            if (draft != null && extra > 0) {
                T(if (extra > 1) "Les $extra appareils vus il y a le plus longtemps seront déconnectés." else "L’appareil vu il y a le plus longtemps sera déconnecté.", Type.small, Modifier.padding(vertical = 8.dp), Lamp)
                Choice("Limiter à ${plural(value, "appareil")}", { act("Limité à ${plural(value, "appareil")}") { app.foyer.invite(member.email, value) } }, icon = Icon.CHECK)
            }
            LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 40.dp)) {
                itemsIndexed(member.devices, { _, d -> d.id }) { _, d ->
                    if (d.here) Fact(named(d), "Cette télé")
                    else Choice("Déconnecter ${named(d)}", { app.state.attempt { app.foyer.disconnect(d.id) } }, "Vu le ${formatMoment(d.seen)}", icon = Icon.CLOSE)
                }
                if (!member.admin) item { Choice("Retirer l’accès", { sure = true }, icon = Icon.CLOSE) }
            }
        }
    }
}

/** Nombre d'appareils permis, un par un : on dépasse rarement deux ou trois. */
@Composable
private fun Stepper(value: Int, initial: Boolean = false, onChange: (Int) -> Unit) = Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    @Composable
    fun step(label: String, icon: Icon, by: Int, first: Boolean) = Tile({ if (value + by in 1..MAX_DEVICES) onChange(value + by) }, Modifier.size(48.dp), label, corner = 24.dp, ring = Color.Transparent, initial = first, align = Alignment.Center) { focused ->
        val able = value + by in 1..MAX_DEVICES
        Box(Modifier.fillMaxSize().background(if (focused) Ink else Color(0x29EDF1EA)), Alignment.Center) { Glyph(icon, 20.dp, (if (focused) Night else Ink).copy(alpha = if (able) 1f else 0.35f)) }
    }
    step("Un appareil de moins", Icon.MINUS, -1, false)
    T(plural(value, "appareil"), Type.strong, Modifier.width(120.dp), align = TextAlign.Center)
    step("Un appareil de plus", Icon.PLUS, 1, initial)
}
