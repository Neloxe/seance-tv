package tv.seance.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeToSequence
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class ImportedItem(
    val type: MediaType,
    /** Identifiant stable dans la source, pour retrouver l'élément d'un import à l'autre. */
    val ref: String,
    val name: String, val year: Int? = null, val providerId: Int? = null,
    /** Date d'ajout annoncée par le fournisseur, en millisecondes. */
    val added: Long? = null,
    val language: String? = null, val category: String? = null
)

private const val MB = 1L shl 20
/** Très au-dessus des vraies listes : une source défaillante ne doit pas remplir la mémoire de la télé. */
const val MAX_LIST = 300 * MB
private const val MAX_DETAILS = 20 * MB
private const val MAX_ITEMS = 400_000
/** Aucun vrai titre n'est aussi long, et le nettoyage des noms ralentit très vite avec leur longueur. */
private const val NAME = 300
private const val CATEGORY = 80
/** Espaces, retours à la ligne, et les trois octets de la marque UTF-8. */
private const val BOM = "\uFEFF"
private val BLANK = setOf(0x20, 0x09, 0x0A, 0x0D, 0xEF, 0xBB, 0xBF)
/** Avant de redemander une liste arrivée coupée. */
private const val AGAIN = 2000L
/** Avant de redemander à un serveur qui a répondu par une erreur. */
private const val BUSY_SERVER = 4000L
/** Sans elles, on lit quand même. */
private const val CATEGORIES_PATIENCE = 20_000L

private val VIDEO_FILE = Regex("(?i)\\.(?:mp4|mkv|avi|mov|m4v|wmv|mpe?g|flv|webm)(?:$|\\?)")
private val HAS_SCHEME = Regex("(?i)^[a-z]+://.*")
private val EXTINF = Regex("(?i)^#EXTINF:\\s*-?[\\d.]*(?:\\s+[\\w\\-]+=\"[^\"]*\")*\\s*,?")
private val TVG_NAME = Regex("(?i)tvg-name=\"([^\"]*)\"")
private val GROUP_TITLE = Regex("(?i)group-title=\"([^\"]*)\"")
private val YEAR_START = Regex("^(?:19|20)\\d{2}")

fun httpUrl(value: String): HttpUrl {
    val text = value.trim()
    return (if (HAS_SCHEME.matches(text)) text else "http://$text").toHttpUrlOrNull() ?: throw SeanceError(Failure.SOURCE_INVALID)
}

fun parseExtinf(line: String): String =
    line.substring(EXTINF.find(line)?.value?.length ?: 0).trim().ifEmpty { TVG_NAME.find(line)?.groupValues?.get(1)?.trim() ?: "" }

/** null : une chaîne en direct. */
fun classify(name: String, url: String): MediaType? = when {
    url.contains("/series/", ignoreCase = true) -> MediaType.TV
    VIDEO_FILE.containsMatchIn(url) || url.contains("/movie/", ignoreCase = true) -> if (isEpisode(name)) MediaType.TV else MediaType.MOVIE
    else -> null
}

/** `group` : l'équivalent d'une catégorie. */
data class M3uEntry(val name: String, val url: String, val group: String? = null)

/** Noms, adresses et groupes, dans l'ordre du fichier. */
fun m3uEntries(lines: Sequence<String>): Sequence<M3uEntry> = sequence {
    var name = ""
    var group: String? = null
    var first = true
    for (raw in lines) {
        val line = raw.removePrefix("\uFEFF").trim()
        if (line.isEmpty()) continue
        if (first && !line.startsWith("#EXT", ignoreCase = true)) throw SeanceError(Failure.SOURCE_INVALID)
        first = false
        if (line.startsWith("#EXTINF:", ignoreCase = true)) {
            name = parseExtinf(line)
            group = GROUP_TITLE.find(line)?.groupValues?.get(1)
        } else if (line.startsWith("#EXTGRP:", ignoreCase = true)) group = group ?: line.substring(8)
        else if (!line.startsWith("#") && name.isNotEmpty()) {
            yield(M3uEntry(name.take(NAME), line, group?.trim()?.take(CATEGORY)?.ifEmpty { null }))
            name = ""
            group = null
        }
    }
}

/** Même nom en deux langues : la langue complète la référence, sans quoi on ne saurait plus laquelle lire. */
private const val SPLIT = '\u001f'
private fun labelOf(entry: M3uEntry, type: MediaType): String = if (type == MediaType.TV) seriesName(entry.name) else entry.name
/** Langue que le nom retenu ne dit pas : elle est dans le groupe, ou après le numéro d'épisode. */
private fun extraLanguage(entry: M3uEntry, label: String): String? =
    if (languageOfName(label) != null) null else languageOfName(entry.name) ?: entry.group?.let(::languageIn)

/** 2 : c'est l'élément cherché. 1 : même nom dans une autre langue, utile seulement si la référence n'en dit aucune. */
fun matchesRef(entry: M3uEntry, type: MediaType, ref: String): Int {
    val language = ref.substringAfter(SPLIT, "").ifEmpty { null }
    val label = labelOf(entry, type)
    if (label != ref.substringBefore(SPLIT) || classify(entry.name, entry.url) != type) return 0
    return if (extraLanguage(entry, label) == language) 2 else if (language != null) 0 else 1
}

fun parseM3u(lines: Sequence<String>, onCount: (Int) -> Unit = {}): List<ImportedItem> {
    val items = LinkedHashMap<String, ImportedItem>()
    for (entry in m3uEntries(lines)) {
        val type = classify(entry.name, entry.url) ?: continue
        // Les épisodes d'une même série ne forment qu'une entrée.
        val label = labelOf(entry, type)
        val extra = extraLanguage(entry, label)
        val ref = if (extra != null) "$label$SPLIT$extra" else label
        if (items.putIfAbsent("$type:$ref", ImportedItem(type, ref, label, language = extra ?: languageOfName(label), category = entry.group)) == null) {
            if (items.size > MAX_ITEMS) throw SeanceError(Failure.SOURCE_TOO_BIG)
            if (items.size % 500 == 0) onCount(items.size)
        }
    }
    return items.values.toList()
}

fun positive(value: Double?): Int? = value?.takeIf { it > 0 && it % 1.0 == 0.0 && it < Int.MAX_VALUE }?.toInt()

/** Compte les octets une fois décompressés, sans croire la taille annoncée. */
class Capped(private val from: InputStream, private val limit: Long) : InputStream() {
    private var size = 0L
    private fun count(n: Int): Int {
        if (n > 0) size += n
        if (size > limit) throw SeanceError(Failure.SOURCE_TOO_BIG)
        return n
    }

    override fun read(): Int = from.read().also { if (it >= 0) count(1) }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = count(from.read(buffer, offset, length))
    override fun close() = from.close()
}

private fun whole(value: String?): Long? = value?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 && it % 1.0 == 0.0 }?.toLong()

private fun moment(value: String?): Long? {
    // En secondes chez presque tous, parfois en millisecondes, ou en toutes lettres. Zéro : sans fin.
    whole(value)?.let { return if (it == 0L) null else if (it > 100_000_000_000) it else it * 1000 }
    return value?.let { runCatching { LocalDate.parse(it.trim().take(10)).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull() }
}

fun readAccount(info: JsonObject, now: Long = System.currentTimeMillis()): Account {
    val expires = moment(info.text("exp_date"))
    val status = info.text("status").orEmpty().lowercase()
    return Account(
        // Zéro veut dire « sans maximum », ou « non précisé ».
        whole(info.text("max_connections"))?.toInt()?.takeIf { it > 0 }, whole(info.text("active_cons"))?.toInt(), expires,
        when {
            status == "expired" || expires != null && expires < now -> AccountState.EXPIRED
            info.int("auth") != 1 || status == "banned" || status == "disabled" -> AccountState.REFUSED
            else -> AccountState.ACTIVE
        }
    )
}

/** Bien des fournisseurs ne tiennent que leur adresse IPv4 : l'IPv6, quand elle existe, mène parfois à un autre serveur. */
object Ipv4First : Dns {
    override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).sortedBy { it is Inet6Address }
}

/** Accès à la source de l'utilisateur. Les erreurs ne citent jamais l'adresse : elle contient souvent les identifiants. */
class SourceClient(base: OkHttpClient = OkHttpClient()) {
    // HTTP/1.1 comme le Mac : bien des serveurs coupent les longues listes en HTTP/2.
    private val http = base.newBuilder().cache(null).protocols(listOf(Protocol.HTTP_1_1)).dns(Ipv4First).readTimeout(120, TimeUnit.SECONDS).connectTimeout(20, TimeUnit.SECONDS).build()

    /** Nom sous lequel chaque serveur nous répond, une fois trouvé. */
    private val names = ConcurrentHashMap<String, String>()

    /** La même demande que le Mac d'abord : un serveur peut bloquer quelque temps qui se présente mal. Certains, à l'inverse, n'acceptent que les lecteurs connus. */
    private fun open(url: HttpUrl): Response {
        fun ask(name: String) = http.newCall(Request.Builder().url(url).header("User-Agent", name).header("Accept", "*/*").header("Accept-Language", "*").header("Sec-Fetch-Mode", "cors").build()).execute()
        val usual = names[url.host] ?: PLAIN_AGENT
        val other = if (usual == USER_AGENT) PLAIN_AGENT else USER_AGENT
        val first = runCatching { ask(usual) }
        val trouble = first.exceptionOrNull()
        if (first.getOrNull()?.isSuccessful == true) return first.getOrThrow()
        // Introuvable, muet ou non sûr : un autre nom n'y changerait rien.
        if (trouble != null && (trouble !is IOException || trouble is UnknownHostException || trouble is InterruptedIOException || trouble is ConnectException || trouble is SSLException)) throw trouble
        val second = runCatching { ask(other) }.getOrNull()
        if (second?.isSuccessful == true) {
            first.getOrNull()?.close()
            names[url.host] = other
            return second
        }
        second?.close()
        return first.getOrThrow()
    }

    private fun detailOf(code: Int, url: HttpUrl): String = listOfNotNull("erreur $code", when (url.queryParameter("action")) {
        null -> if (url.encodedPath.endsWith("player_api.php")) "à la connexion" else null
        "get_vod_streams" -> "sur les films"
        "get_series" -> "sur les séries"
        else -> null
    }).joinToString(" ")

    /** Un serveur chargé se reprend souvent en quelques secondes. */
    private suspend fun <T> twice(action: suspend () -> T): T = try {
        action()
    } catch (failure: SeanceError) {
        if (failure.failure != Failure.SOURCE_REFUSING) throw failure
        delay(BUSY_SERVER)
        action()
    }

    private suspend fun <T> read(url: HttpUrl, limit: Long, action: (InputStream) -> T): T = withContext(Dispatchers.IO) {
        try {
            open(url).use { response ->
                if (response.code == 401 || response.code == 403) throw SeanceError(Failure.SOURCE_AUTH)
                if (!response.isSuccessful) throw SeanceError(Failure.SOURCE_REFUSING, detail = detailOf(response.code, url))
                action(Capped(response.body!!.byteStream(), limit))
            }
        } catch (error: IOException) {
            throw SeanceError(when (error) {
                is UnknownHostException -> Failure.SOURCE_ADDRESS
                is SSLException -> Failure.SOURCE_UNSAFE
                else -> Failure.SOURCE_UNREACHABLE
            })
        }
    }

    suspend fun <T> m3u(input: SourceInput.M3u, action: (Sequence<String>) -> T): T =
        read(httpUrl(input.url), MAX_LIST) { stream -> stream.bufferedReader().useLines(action) }

    private fun root(input: SourceInput.Xtream): String {
        // Ni question, ni ancre : une adresse copiée avec « #… » perdrait le chemin ajouté derrière.
        val url = httpUrl(input.server).newBuilder().query(null).fragment(null).build()
        return url.toString().removeSuffix("player_api.php").removeSuffix("get.php").trimEnd('/')
    }

    private fun api(input: SourceInput.Xtream, vararg params: Pair<String, String>): HttpUrl =
        httpUrl("${root(input)}/player_api.php").newBuilder()
            .addQueryParameter("username", input.username).addQueryParameter("password", input.password)
            .apply { for ((name, value) in params) addQueryParameter(name, value) }.build()

    suspend fun call(input: SourceInput.Xtream, vararg params: Pair<String, String>): JsonObject? = read(api(input, *params), MAX_DETAILS) { stream ->
        val text = stream.bufferedReader().readText()
        runCatching { json.parseToJsonElement(text.removePrefix(BOM)) }.getOrElse { throw SeanceError(Failure.SOURCE_INVALID) }.obj
    }

    /** Un catalogue pèse plusieurs dizaines de Mo : on le lit élément par élément. Une liste coupée n'est jamais prise pour une liste entière. */
    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun each(input: SourceInput.Xtream, action: String, use: (JsonObject) -> Unit) = read(api(input, "action" to action), MAX_LIST) { stream ->
        val body = stream.buffered(1 shl 16)
        // Pas une liste : certains serveurs répondent autre chose quand la rubrique est vide.
        if (!startsList(body)) return@read
        try {
            for (row in json.decodeToSequence<JsonElement>(body, DecodeSequenceMode.ARRAY_WRAPPED)) row.obj?.let(use)
        } catch (_: IllegalArgumentException) {
            throw SeanceError(Failure.SOURCE_PARTIAL)
        }
    }

    /** Passe les blancs et la marque d'encodage, puis s'arrête devant le premier signe. */
    private fun startsList(body: InputStream): Boolean {
        while (true) {
            body.mark(1)
            val next = body.read()
            if (next in BLANK) continue
            if (next >= 0) body.reset()
            return next == '['.code
        }
    }

    private suspend fun categories(input: SourceInput.Xtream, action: String): Map<String, String> = orElse(emptyMap()) {
        withTimeoutOrNull(CATEGORIES_PATIENCE) {
            buildMap {
                each(input, action) { row ->
                    val id = row.text("category_id")
                    row.filled("category_name")?.let { if (id != null) put(id, it.trim().take(CATEGORY)) }
                }
            }
        } ?: emptyMap()
    }

    fun file(input: SourceInput.Xtream, kind: String, id: String, extension: String): String {
        val encode = { text: String -> URLEncoder.encode(text, "UTF-8").replace("+", "%20") }
        return "${root(input)}/$kind/${encode(input.username)}/${encode(input.password)}/${encode(id)}.$extension"
    }

    /** Une liste M3U ne dit rien de l'abonnement. Une panne du fournisseur ne doit rien empêcher : null aussi. */
    suspend fun account(input: SourceInput, patience: Long): Account? = if (input !is SourceInput.Xtream) null else withTimeoutOrNull(patience) {
        try {
            runInterruptible(Dispatchers.IO) { quick(api(input)) }?.child("user_info")?.let { readAccount(it) }
        } catch (_: IOException) {
            null
        }
    }

    /** Pour les réglages : ici, un fournisseur muet se dit. Un deuxième essai évite d'alarmer pour un raté passager. */
    suspend fun checkup(input: SourceInput, patience: Long): Checkup {
        if (input !is SourceInput.Xtream) return Checkup(null)
        repeat(2) {
            val answer = withTimeoutOrNull(patience) {
                try {
                    runInterruptible(Dispatchers.IO) {
                        open(api(input)).use { response ->
                            when {
                                response.code == 401 || response.code == 403 -> Checkup(Account(null, null, null, AccountState.REFUSED))
                                !response.isSuccessful -> null
                                else -> Checkup(runCatching { json.parseToJsonElement(Capped(response.body!!.byteStream(), MB).bufferedReader().readText().removePrefix(BOM)).obj }.getOrNull()?.child("user_info")?.let { readAccount(it) })
                            }
                        }
                    }
                } catch (_: IOException) {
                    null
                }
            }
            if (answer != null) return answer
        }
        return Checkup(null, down = true)
    }

    private fun quick(url: HttpUrl): JsonObject? = open(url).use { response ->
        runCatching { json.parseToJsonElement(Capped(response.body!!.byteStream(), MB).bufferedReader().readText().removePrefix(BOM)).obj }.getOrNull()
    }

    /** Vérifie les identifiants sans rien importer. */
    suspend fun check(input: SourceInput) {
        when (input) {
            is SourceInput.Xtream -> {
                val user = call(input).child("user_info") ?: throw SeanceError(Failure.SOURCE_INVALID)
                if (user.int("auth") != 1) throw SeanceError(Failure.SOURCE_AUTH)
            }
            is SourceInput.M3u -> m3u(input) { lines -> m3uEntries(lines).firstOrNull() } ?: throw SeanceError(Failure.SOURCE_EMPTY)
        }
    }

    suspend fun import(input: SourceInput, onCount: (Int) -> Unit): List<ImportedItem> {
        val items = when (input) {
            is SourceInput.M3u -> m3u(input) { parseM3u(it, onCount) }
            is SourceInput.Xtream -> {
                twice { check(input) }
                ArrayList<ImportedItem>().also { found ->
                    val collect = { type: MediaType, idField: String, categories: Map<String, String> ->
                        { row: JsonObject ->
                            val name = (row.filled("name") ?: row.filled("title"))?.take(NAME)?.trim()
                            val id = row.filled(idField)
                            if (name != null && id != null) {
                                val year = sequenceOf("year", "release_date", "releaseDate", "releasedate")
                                    .firstNotNullOfOrNull { key -> row.text(key)?.let { YEAR_START.find(it)?.value?.toInt() } }
                                val added = positive(row.number("added") ?: row.number("last_modified"))
                                if (found.size >= MAX_ITEMS) throw SeanceError(Failure.SOURCE_TOO_BIG)
                                val own = (listOfNotNull(row.text("category_id")) + (row["category_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content })
                                    .mapNotNull { categories[it] }
                                // Un titre peut être rangé aussi dans « Nouveautés » : on retient la catégorie qui dit la langue.
                                val category = own.firstOrNull { languageIn(it) != null } ?: own.firstOrNull()
                                found += ImportedItem(type, id, name, year, positive(row.number("tmdb") ?: row.number("tmdb_id")), added?.let { it * 1000L },
                                    languageOfName(name) ?: category?.let(::languageIn), category)
                                if (found.size % 250 == 0) onCount(found.size)
                            }
                        }
                    }
                    /** Une coupure passagère mérite un deuxième essai, depuis le début. */
                    suspend fun list(action: String, use: (JsonObject) -> Unit) {
                        val before = found.size
                        try {
                            twice { each(input, action, use) }
                        } catch (failure: SeanceError) {
                            if (failure.failure != Failure.SOURCE_PARTIAL) throw failure
                            found.subList(before, found.size).clear()
                            delay(AGAIN)
                            each(input, action, use)
                        }
                    }
                    list("get_vod_streams", collect(MediaType.MOVIE, "stream_id", categories(input, "get_vod_categories")))
                    list("get_series", collect(MediaType.TV, "series_id", categories(input, "get_series_categories")))
                }
            }
        }
        if (items.isEmpty()) throw SeanceError(Failure.SOURCE_EMPTY)
        return items
    }

    companion object {
        /** Certains fournisseurs refusent les lecteurs qu'ils ne connaissent pas. */
        const val USER_AGENT = "VLC/3.0.21 LibVLC/3.0.21"
        /** Celui que le Mac présente pour lire les listes. */
        private const val PLAIN_AGENT = "node"
    }
}
