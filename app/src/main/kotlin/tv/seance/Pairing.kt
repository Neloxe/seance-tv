package tv.seance

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.seance.core.Failure
import tv.seance.core.HomeState
import tv.seance.core.HomeStatus
import tv.seance.core.SeanceError
import tv.seance.core.SourceInput
import tv.seance.core.httpUrl
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

private const val MAX_BODY = 20_000

/**
 * Petite page servie par la télé sur le Wi-Fi de la maison, le temps de l'écran de connexion : on y tape ses
 * identifiants au téléphone. L'adresse contient un code aléatoire, affiché seulement à l'écran.
 */
class Pairing(private val app: SeanceApp, private val step: () -> Step, /** Première ouverture : on peut aussi se passer de foyer. */ private val choice: Boolean, private val onDone: () -> Unit) : AutoCloseable {
    sealed interface Step {
        class Source(val source: Boolean, val key: Boolean) : Step
        /** Entrer dans un foyer : la page suit l'écran de la télé. */
        data object Door : Step
    }

    private val server = ServerSocket(0)
    private val code = String(CharArray(6) { LETTERS[SecureRandom().nextInt(LETTERS.length)] })
    val url: String? = address()?.let { "http://$it:${server.localPort}/$code" }

    init {
        // Hors de l'écran : il se ferme dès la connexion réussie, avant que le téléphone ait reçu sa réponse.
        app.scope.launch(Dispatchers.IO) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                launch { runCatching { socket.use { serve(it) } } }
            }
        }
    }

    override fun close() = server.close()

    private fun address(): String? = NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.asSequence() }.filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
        // Le Wi-Fi et l'Ethernet avant un éventuel VPN.
        .sortedBy { a -> if (a.hostAddress!!.startsWith("192.168.")) 0 else 1 }.firstOrNull()?.hostAddress

    private suspend fun serve(socket: Socket) {
        socket.soTimeout = 15_000
        val input = socket.getInputStream()
        val (method, path) = line(input).split(' ').let { it[0] to it.getOrElse(1) { "" } }
        var length = 0
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
        }
        val (status, body) = when {
            path != "/$code" -> 404 to page("<h1>Page introuvable</h1><p>Scannez de nouveau le code affiché sur la télé.</p>")
            method == "POST" && length in 1..MAX_BODY -> {
                val bytes = ByteArray(length)
                var read = 0
                while (read < length) read += input.read(bytes, read, length - read).also { if (it < 0) return }
                val form = String(bytes).split('&').associate { pair ->
                    val (name, value) = pair.split('=', limit = 2) + listOf("", "")
                    name to URLDecoder.decode(value, "UTF-8").trim()
                }
                submit(form)
            }
            else -> 200 to page(current(emptyMap(), null))
        }
        val bytes = body.toByteArray()
        socket.getOutputStream().run {
            write("HTTP/1.1 $status OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
    }

    private suspend fun submit(form: Map<String, String>): Pair<Int, String> {
        val door = app.door
        return try {
            when {
                "email" in form -> door.send(form.getValue("email"))
                "code" in form -> door.verify(form.getValue("code"))
                "ask" in form -> door.send(door.email)
                "back" in form -> door.back()
                "alone" in form -> withContext(Dispatchers.Main) { door.alone = true }
                else -> {
                    connect(app, form)
                    withContext(Dispatchers.Main) { onDone() }
                    return 200 to page("<h1>C’est fait</h1><p>Votre télé prépare vos films et vos séries. Vous pouvez poser le téléphone.</p>")
                }
            }
            200 to page(current(emptyMap(), null))
        } catch (error: SeanceError) {
            200 to page(current(form, message(error)))
        }
    }

    private suspend fun current(values: Map<String, String>, error: String?): String = when (val now = withContext(Dispatchers.Main) { step() }) {
        is Step.Source -> form(now, values, error)
        Step.Door -> withContext(Dispatchers.Main) { door(values, error) }
    }

    private fun alert(error: String?): String = error?.let { "<p class=error role=alert>${escape(it)}</p>" } ?: ""
    private fun button(text: String, busy: String, name: String? = null, quiet: Boolean = false): String =
        """<form method=post onsubmit="let b=this.querySelector('button');b.disabled=true;b.textContent='$busy'">${name?.let { "<input type=hidden name=$it value=1>" } ?: ""}<button${if (quiet) " class=quiet" else ""}>$text</button></form>"""
    private fun ask(title: String, text: String, error: String?, input: String, action: String, busy: String): String =
        """<h1>$title</h1><p>$text</p>${alert(error)}<form method=post onsubmit="let b=this.querySelector('button');b.disabled=true;b.textContent='$busy'">$input<button>$action</button></form>"""

    private fun door(values: Map<String, String>, error: String?): String {
        val door = app.door
        val status = app.foyer.status.value ?: HomeStatus()
        val email = escape(door.email)
        // La page se tient à jour : l'accord de l'administrateur ou un geste sur la télé la font avancer.
        val follow = """<script>setInterval(async()=>{try{let t=await(await fetch(location.pathname)).text(),d=new DOMParser().parseFromString(t,'text/html');if(d.body.dataset.step!==document.body.dataset.step)location.replace(location.pathname)}catch{document.querySelector('h1').textContent='La suite est sur la télé'}},3000)</script>"""
        return when {
            status.state == HomeState.ON -> "<h1>Vous êtes entré</h1><p>La télé reçoit les films et les séries du foyer. Vous pouvez poser le téléphone.</p>$follow"
            status.state == HomeState.FULL -> "<h1>Toutes les places sont prises</h1><p>Choisissez sur la télé quel appareil déconnecter.</p>$follow"
            door.sent -> ask(
                "Votre code", "Il vient de partir à $email. Regardez aussi dans les indésirables.", error,
                """<label>Code à 6 chiffres<input name=code inputmode=numeric autocomplete=one-time-code required autofocus></label>""", "Entrer", "Vérification…"
            ) + button("Changer d’adresse", "…", "back", true) + follow
            status.state == HomeState.WAITING -> "<h1>Votre place est demandée</h1><p>$email est inscrite. L’administrateur du foyer doit accepter votre demande ; cette page avancera d’elle-même.</p>" + alert(error) + button("Changer d’adresse", "…", "back", true) + follow
            status.state == HomeState.REFUSED -> "<h1>Accès refusé</h1><p>L’administrateur du foyer a refusé l’accès à $email.</p>" + alert(error) + button("Changer d’adresse", "…", "back", true) + follow
            status.state == HomeState.ACCEPTED || status.state == HomeState.EXPIRED ->
                "<h1>${if (status.state == HomeState.ACCEPTED) "Votre place est prête" else "Votre connexion a expiré"}</h1><p>Un code va partir à $email.</p>" + alert(error) + button("Recevoir un code", "Envoi…", "ask") + button(if (status.state == HomeState.ACCEPTED) "Changer d’adresse" else "Quitter le foyer", "…", "back", true) + follow
            else -> ask(
                "Votre adresse e-mail", "Elle vous relie au foyer d’un proche, qui partage ses films et ses séries. S’il ne vous a pas encore invité, il recevra votre demande.", error,
                """<label>Adresse e-mail<input name=email type=email autocomplete=email required value="${escape(values["email"] ?: "")}"></label>""", "Continuer", "Envoi…"
            ) + (if (choice) button("J’ai mon propre abonnement", "…", "alone", true) else "") + follow
        }
    }

    private fun form(step: Step.Source, values: Map<String, String>, error: String?): String {
        fun field(name: String, label: String, type: String = "text", hint: String = ""): String =
            """<label>$label<input name="$name" type="$type" value="${escape(if (type == "password") "" else values[name] ?: "")}" placeholder="$hint" autocapitalize="none" autocorrect="off" autocomplete="off" spellcheck="false"></label>"""
        val source = """<h2>Votre abonnement</h2>${field("server", "Adresse du serveur", "url", "http://exemple.com:8080")}${field("username", "Nom d’utilisateur")}${field("password", "Mot de passe", "password")}
<details${if (values["m3u"].isNullOrEmpty()) "" else " open"}><summary>J’ai plutôt un lien M3U</summary>${field("m3u", "Lien de la liste", "url", "http://…")}</details>"""
        return """<h1>${if (step.source) "Connecter la télé" else "Votre clé TMDB"}</h1>${alert(error)}<form method=post>${if (step.source) source else ""}
${if (step.key) "${if (step.source) "<h2>Votre clé TMDB</h2>" else ""}<p>Gratuite, sur themoviedb.org : Paramètres, puis API. Elle sert à trouver les affiches et les résumés.</p>${field("key", "Clé API")}" else ""}
<button>Envoyer à la télé</button></form><script>document.forms[0].onsubmit=e=>{let b=e.target.querySelector('button');b.disabled=true;b.textContent='Vérification…'}</script>"""
    }

    companion object {
        private const val LETTERS = "abcdefghjkmnpqrstuvwxyz23456789"

        /** Vérifie puis enregistre ce qui a été saisi, au téléphone comme à la télé. */
        suspend fun connect(app: SeanceApp, form: Map<String, String>) {
            val value = { name: String -> form[name].orEmpty() }
            val source = when {
                value("m3u").isNotEmpty() -> SourceInput.M3u(httpUrl(value("m3u")).toString())
                value("server").isNotEmpty() || value("username").isNotEmpty() -> SourceInput.Xtream(httpUrl(value("server")).toString(), value("username"), value("password"))
                else -> null
            }
            val first = app.library.shelf.read { sources() }.isEmpty()
            if (source == null && first) throw SeanceError(Failure.SOURCE_INVALID)
            if (source == null && value("key").isEmpty()) throw SeanceError(Failure.INVALID_KEY)
            if (app.settings.tmdbKey == null || value("key").isNotEmpty()) app.useKey(value("key").ifEmpty { throw SeanceError(Failure.INVALID_KEY) })
            // Une nouvelle clé se partage aussi ; avec une source, c'est son arrivée qui prévient le foyer.
            if (source == null) app.scope.launch { app.foyer.refresh() }
            if (source != null) {
                app.sources.check(source)
                app.state.import(httpUrl(if (source is SourceInput.Xtream) source.server else (source as SourceInput.M3u).url).host, source)
            }
        }

        private fun line(input: InputStream): String = buildString {
            while (length < 4096) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                if (c != '\r'.code) append(c.toChar())
            }
        }

        private fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")

        /** L'étape sert au téléphone à voir que l'écran de la télé a changé. */
        private fun page(body: String): String = """<!doctype html><html lang=fr><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>Séance</title><style>
:root{color-scheme:dark}*{box-sizing:border-box}body{margin:0 auto;max-width:480px;padding:32px 20px 48px;background:#0c1518;color:#edf1ea;font:17px/1.5 system-ui,sans-serif}
h1{font-size:28px;line-height:1.15;margin:0 0 20px}h2{font-size:19px;margin:32px 0 8px}p{color:#a3b3b2;margin:0 0 12px}label{display:block;margin:14px 0;font-weight:600}
input{display:block;width:100%;margin-top:6px;padding:14px;border:1px solid #2a3b40;border-radius:10px;background:#142125;color:inherit;font:inherit;font-weight:400}
input:focus-visible,button:focus-visible,summary:focus-visible{outline:3px solid #ffbd73;outline-offset:2px}summary{padding:12px 0;color:#a3b3b2}
button{width:100%;margin-top:28px;padding:16px;border:0;border-radius:10px;background:#ffbd73;color:#2a1703;font:inherit;font-weight:700}button:disabled{opacity:.6}
.error{padding:14px;border-radius:10px;background:#3b1c1a;color:#ffd0c7}.quiet{margin-top:12px;background:none;color:#a3b3b2;border:1px solid #2a3b40}</style><body data-step="${escape(body.substringAfter("<h1>").substringBefore("</h1>"))}">$body</html>"""
    }
}

fun message(error: SeanceError): String {
    val account = error.account
    return when {
        error.failure == Failure.STREAM_LIMIT && account?.max != null -> "${if (account.max == 1) "La seule lecture permise" else "Les ${account.max} lectures permises"} par votre abonnement ${if (account.max == 1) "semble déjà utilisée" else "semblent déjà utilisées"}. Arrêtez l’autre écran, ou essayez quand même."
        error.failure == Failure.ACCOUNT_EXPIRED && account?.expires != null -> "Votre abonnement a expiré le ${tv.seance.ui.formatDay(account.expires!!)}. Renouvelez-le chez votre fournisseur."
        else -> message(error.failure, error.detail)
    }
}

/** `detail` : la réponse exacte du fournisseur, à citer pour chercher la cause. */
fun message(failure: Failure, detail: String?): String = (detail?.let { it.replaceFirstChar(Char::uppercase) + ". " } ?: "") + message(failure)

fun message(failure: Failure): String = when (failure) {
    Failure.INVALID_KEY -> "TMDB refuse cette clé. Vérifiez-la sur themoviedb.org."
    Failure.NETWORK -> "Les affiches et les fiches n’arrivent pas. Vérifiez la connexion Internet de la télé."
    Failure.RATE_LIMIT -> "Trop de demandes à la fois. Réessayez dans une minute."
    Failure.NOT_FOUND -> "Ce titre n’existe plus."
    Failure.SOURCE_AUTH -> "Le fournisseur refuse ce nom d’utilisateur ou ce mot de passe."
    Failure.SOURCE_UNREACHABLE -> "Le fournisseur ne répond pas. Vérifiez l’adresse."
    Failure.SOURCE_ADDRESS -> "Cette télé ne trouve pas l’adresse du fournisseur. Vérifiez-la, puis la connexion de la télé."
    Failure.SOURCE_UNSAFE -> "Cette télé ne peut pas ouvrir une connexion sûre avec le fournisseur. Vérifiez la date et l’heure de la télé."
    Failure.SOURCE_REFUSING -> "Le fournisseur répond, mais ne donne pas sa liste."
    Failure.SOURCE_INVALID -> "Cette adresse ne mène pas à un abonnement."
    Failure.SOURCE_EMPTY -> "Cette source ne contient ni film ni série."
    Failure.BUSY -> "Un import est déjà en cours."
    Failure.STREAM_MISSING -> "Cette vidéo n’est plus proposée par le fournisseur."
    Failure.STREAM_REFUSED -> "Le fournisseur refuse la lecture. Votre abonnement est peut-être déjà utilisé sur un autre appareil."
    Failure.STREAM_LIMIT -> "Toutes les lectures permises par votre abonnement semblent déjà utilisées."
    Failure.STREAM_FAILED -> "Votre télé ne sait pas lire cette vidéo. Essayez une autre version depuis la fiche."
    Failure.ACCOUNT_EXPIRED -> "Votre abonnement a expiré. Renouvelez-le chez votre fournisseur."
    Failure.SOURCE_PARTIAL -> "Le fournisseur n’a envoyé qu’une partie de sa liste. L’ancienne est conservée."
    Failure.SOURCE_TOO_BIG -> "Cette liste est anormalement grande : Séance l’a refusée. Rien n’a été modifié."
    Failure.HOME_OFFLINE -> "Le service du foyer ne répond pas. Vos films restent accessibles, la suite reprendra d’elle-même."
    Failure.HOME_OUTDATED -> "Cette version de Séance ne sait plus parler au foyer. Mettez l’app à jour."
    Failure.HOME_WAIT -> "Trop de demandes en peu de temps. Attendez une minute, puis réessayez."
    Failure.HOME_EMAIL -> "Cette adresse e-mail n’est pas acceptée. Vérifiez-la."
    Failure.HOME_CODE -> "Ce code n’est pas le bon, ou il a expiré. Demandez-en un nouveau."
    Failure.HOME_EXPIRED -> "Votre connexion au foyer a expiré. Demandez un nouveau code."
    Failure.HOME_REMOVED -> "Cette télé n’est plus reliée au foyer. Vous pouvez y revenir si votre adresse est toujours invitée."
    Failure.HOME_FULL -> "Cette adresse a déjà tous ses appareils. Retirez-en un pour continuer."
    Failure.HOME_UNINVITED -> "Cette adresse n’est plus invitée. Demandez à l’administrateur du foyer."
    Failure.UNKNOWN -> "Une erreur est survenue. Réessayez."
}
