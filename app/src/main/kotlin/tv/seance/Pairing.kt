package tv.seance

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.seance.core.Failure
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
class Pairing(private val app: SeanceApp, private val needsKey: Boolean, private val onDone: () -> Unit) : AutoCloseable {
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
            else -> 200 to page(form(emptyMap(), null))
        }
        val bytes = body.toByteArray()
        socket.getOutputStream().run {
            write("HTTP/1.1 $status OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
    }

    private suspend fun submit(form: Map<String, String>): Pair<Int, String> = try {
        connect(app, form)
        withContext(Dispatchers.Main) { onDone() }
        200 to page("<h1>C’est fait</h1><p>Votre télé prépare vos films et vos séries. Vous pouvez poser le téléphone.</p>")
    } catch (error: SeanceError) {
        200 to page(form(form, message(error.failure)))
    }

    private fun form(values: Map<String, String>, error: String?): String {
        fun field(name: String, label: String, type: String = "text", hint: String = ""): String =
            """<label>$label<input name="$name" type="$type" value="${escape(if (type == "password") "" else values[name] ?: "")}" placeholder="$hint" autocapitalize="none" autocorrect="off" autocomplete="off" spellcheck="false"></label>"""
        return """<h1>Connecter la télé</h1>${error?.let { "<p class=error role=alert>${escape(it)}</p>" } ?: ""}<form method=post>
<h2>Votre abonnement</h2>${field("server", "Adresse du serveur", "url", "http://exemple.com:8080")}${field("username", "Nom d’utilisateur")}${field("password", "Mot de passe", "password")}
<details${if (values["m3u"].isNullOrEmpty()) "" else " open"}><summary>J’ai plutôt un lien M3U</summary>${field("m3u", "Lien de la liste", "url", "http://…")}</details>
${if (needsKey) "<h2>Votre clé TMDB</h2><p>Gratuite, sur themoviedb.org : Paramètres, puis API. Elle sert à trouver les affiches et les résumés.</p>${field("key", "Clé API")}" else ""}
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
            if (app.settings.tmdbKey == null || value("key").isNotEmpty()) app.useKey(value("key").ifEmpty { throw SeanceError(Failure.INVALID_KEY) })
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

        private fun page(body: String): String = """<!doctype html><html lang=fr><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>Séance</title><style>
:root{color-scheme:dark}*{box-sizing:border-box}body{margin:0 auto;max-width:480px;padding:32px 20px 48px;background:#0c1518;color:#edf1ea;font:17px/1.5 system-ui,sans-serif}
h1{font-size:28px;line-height:1.15;margin:0 0 20px}h2{font-size:19px;margin:32px 0 8px}p{color:#a3b3b2;margin:0 0 12px}label{display:block;margin:14px 0;font-weight:600}
input{display:block;width:100%;margin-top:6px;padding:14px;border:1px solid #2a3b40;border-radius:10px;background:#142125;color:inherit;font:inherit;font-weight:400}
input:focus-visible,button:focus-visible,summary:focus-visible{outline:3px solid #ffbd73;outline-offset:2px}summary{padding:12px 0;color:#a3b3b2}
button{width:100%;margin-top:28px;padding:16px;border:0;border-radius:10px;background:#ffbd73;color:#2a1703;font:inherit;font-weight:700}button:disabled{opacity:.6}
.error{padding:14px;border-radius:10px;background:#3b1c1a;color:#ffd0c7}</style>$body</html>"""
    }
}

fun message(failure: Failure): String = when (failure) {
    Failure.INVALID_KEY -> "TMDB refuse cette clé. Vérifiez-la sur themoviedb.org."
    Failure.NETWORK -> "TMDB ne répond pas. Vérifiez la connexion Internet de la télé."
    Failure.RATE_LIMIT -> "TMDB demande de patienter. Réessayez dans une minute."
    Failure.NOT_FOUND -> "Ce titre n’existe plus."
    Failure.SOURCE_AUTH -> "Le fournisseur refuse ce nom d’utilisateur ou ce mot de passe."
    Failure.SOURCE_UNREACHABLE -> "Le fournisseur ne répond pas. Vérifiez l’adresse."
    Failure.SOURCE_INVALID -> "Cette adresse ne mène pas à un abonnement."
    Failure.SOURCE_EMPTY -> "Cette source ne contient ni film ni série."
    Failure.BUSY -> "Un import est déjà en cours."
    Failure.STREAM_MISSING -> "Cette vidéo n’est plus proposée par le fournisseur."
    Failure.UNKNOWN -> "Une erreur est survenue. Réessayez."
}
