package tv.seance.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

// Le foyer partage une clé TMDB et des sources entre les adresses invitées. Même service et mêmes règles que l'app pour Mac.

/** Contenu de l'espace du foyer. */
data class Space(val key: String? = null, val sources: Map<String, SourceInput> = emptyMap())

/** Empreintes de ce que cette télé avait en commun avec l'espace la dernière fois. */
@Serializable
data class Common(val key: String? = null, val sources: Map<String, String> = emptyMap())

data class Plan(
    val next: Space,
    /** Sources à importer, ou à reprendre avec de nouveaux identifiants. */
    val bring: List<String>,
    val drop: List<String>,
    val key: String?
)

private fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

private val SCHEME = Regex("^https?://")
/** Doit rester identique à celui du Mac : la même source ajoutée à la main sur deux appareils n'en fait qu'une. */
fun idOf(input: SourceInput): String = hash(
    when (input) {
        is SourceInput.M3u -> "m3u ${input.url.trim()}"
        is SourceInput.Xtream -> "xtream ${input.server.trim().lowercase().replace(SCHEME, "").trimEnd('/')} ${input.username}"
    }
)

fun markOf(key: String): String = hash(key)
fun markOf(input: SourceInput): String = hash(
    when (input) {
        is SourceInput.Xtream -> listOf(input.server, input.username, input.password).joinToString("\u0000")
        is SourceInput.M3u -> input.url
    }
)

/** Deux écritures de la même adresse (port 80 dit ou non, majuscules) ne doivent pas donner deux sources. */
private fun plain(input: SourceInput): String = runCatching {
    when (input) {
        is SourceInput.Xtream -> httpUrl(input.server).let { "${it.host}:${it.port}${it.encodedPath.trimEnd('/')} ${input.username}" }
        is SourceInput.M3u -> httpUrl(input.url).toString()
    }
}.getOrElse { idOf(input) }

/**
 * Rapproche la télé et l'espace. Seul l'administrateur le modifie ; les sources ajoutées par un membre restent chez lui.
 * Une source absente d'ici n'est retirée de l'espace que si l'administrateur l'a retirée (`removed`) :
 * une bibliothèque effacée ou un import raté ne doit rien supprimer sur les autres appareils.
 */
fun merge(admin: Boolean, local: Space, remote: Space, common: Common, removed: Collection<String>): Plan {
    val next = LinkedHashMap<String, SourceInput>()
    val bring = mutableListOf<String>()
    val drop = mutableListOf<String>()
    for (id in remote.sources.keys + local.sources.keys) {
        if (admin && id in removed) continue
        val here = local.sources[id]
        val there = remote.sources[id]
        val before = common.sources[id]
        if (here != null && there != null) {
            val changedHere = admin && before != null && markOf(here) != before && markOf(there) == before
            next[id] = if (changedHere) here else there
            if (!changedHere && markOf(here) != markOf(there)) bring += id
        } else if (here != null) {
            if (before != null && (!admin || before == markOf(here))) drop += id else if (admin) next[id] = here
        } else {
            next[id] = there!!
            bring += id
        }
    }
    val changedHere = local.key != null && common.key != null && markOf(local.key) != common.key
    if (admin && local.key != null && (remote.key == null || changedHere && markOf(remote.key) == common.key)) return Plan(Space(local.key, next), bring, drop, null)
    // Une clé retirée de cette télé n'y revient pas d'elle-même.
    val key = remote.key?.takeIf { it != local.key && !(local.key == null && markOf(it) == common.key) }
    return Plan(Space(remote.key, next), bring, drop, key)
}

fun sameSpace(a: Space, b: Space): Boolean = a.key == b.key && a.sources.mapValues { markOf(it.value) } == b.sources.mapValues { markOf(it.value) }

/** Ne retient que ce que l'app sait lire. */
fun readSpace(text: String?): Space {
    val raw = text?.let { runCatching { json.parseToJsonElement(it).obj }.getOrNull() }
    val inputs = raw.objects("sources").mapNotNull { s ->
        when (s.text("kind")) {
            "xtream" -> SourceInput.Xtream(s.text("server") ?: return@mapNotNull null, s.text("username") ?: return@mapNotNull null, s.text("password") ?: return@mapNotNull null)
            "m3u-url" -> SourceInput.M3u(s.text("url") ?: return@mapNotNull null)
            else -> null
        }
    }
    return Space(raw.text("key"), inputs.associateBy(::idOf))
}

fun writeSpace(space: Space): String = buildJsonObject {
    put("key", space.key)
    put("sources", buildJsonObject {
        for ((id, input) in space.sources) put(id, buildJsonObject {
            when (input) {
                is SourceInput.Xtream -> {
                    put("kind", "xtream")
                    put("server", input.server)
                    put("username", input.username)
                    put("password", input.password)
                }
                is SourceInput.M3u -> {
                    put("kind", "m3u-url")
                    put("url", input.url)
                }
            }
        })
    })
}.toString()

@Serializable
class Session(val access: String, val refresh: String, /** En millisecondes. */ val expires: Long)

private const val EARLY = 60_000L
private val REASONS = mapOf(
    "appareil-inconnu" to Failure.HOME_REMOVED, "trop-d-appareils" to Failure.HOME_FULL, "non-invite" to Failure.HOME_UNINVITED,
    "adresse-invalide" to Failure.HOME_EMAIL, "trop-de-demandes" to Failure.HOME_WAIT
)
private val JSON_TYPE = "application/json".toMediaType()

/** Dialogue avec Supabase, ou avec le service d'essai qui lui ressemble. `onSession` est appelé à chaque renouvellement. */
class HomeService(private val url: String, /** Clé publique du projet : elle ne donne aucun droit à elle seule. */ private val key: String, base: OkHttpClient, private val onSession: suspend (Session) -> Unit) {
    private class Answer(val status: Int, val data: JsonElement?)

    private val http = base.newBuilder().cache(null).followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build()
    private val renewing = Mutex()

    private suspend fun send(path: String, body: JsonObject, access: String = key): Answer = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url + path).header("apikey", key).header("Authorization", "Bearer $access").post(body.toString().toRequestBody(JSON_TYPE)).build()
            http.newCall(request).execute().use { response ->
                val text = response.body!!.string()
                Answer(response.code, if (text.isBlank()) null else json.parseToJsonElement(text))
            }
        } catch (error: IOException) {
            throw SeanceError(Failure.HOME_OFFLINE, error)
        } catch (error: IllegalArgumentException) {
            // Une page de connexion à un Wi-Fi public, par exemple.
            throw SeanceError(Failure.HOME_OFFLINE, error)
        }
    }

    private fun check(answer: Answer, refusal: Failure): JsonElement? {
        if (answer.status < 300) return answer.data
        val reason = answer.data.obj?.let { it.text("message") ?: it.text("msg") }
        throw SeanceError(if (answer.status == 429) Failure.HOME_WAIT else if (answer.status >= 500 || answer.status < 400) Failure.HOME_OFFLINE else REASONS[reason] ?: refusal)
    }

    private fun session(data: JsonElement?): Session = data.obj.let {
        Session(it.text("access_token") ?: throw SeanceError(Failure.HOME_OFFLINE), it.text("refresh_token") ?: throw SeanceError(Failure.HOME_OFFLINE), System.currentTimeMillis() + (it.int("expires_in") ?: 3600) * 1000L)
    }

    private var current: Session? = null
    /** Un jeton de relance ne sert qu'une fois : deux demandes en même temps fermeraient la connexion. */
    private suspend fun renew(old: Session): Session = renewing.withLock {
        current?.takeIf { it.refresh != old.refresh && it.expires > old.expires }?.let { return it }
        session(check(send("/auth/v1/token?grant_type=refresh_token", buildJsonObject { put("refresh_token", old.refresh) }), Failure.HOME_EXPIRED)).also {
            current = it
            onSession(it)
        }
    }

    /** Inscrit l'adresse si elle est inconnue, et dit où en est la demande : « invite », « attente » ou « refuse ». */
    suspend fun ask(email: String): String? {
        val answer = send("/rest/v1/rpc/demander", buildJsonObject { put("email", email) })
        // Ouverte à tous : un refus d'accès veut dire que ce service, plus ancien, ne connaît pas la fonction.
        if (answer.status in listOf(401, 403, 404)) throw SeanceError(Failure.HOME_OUTDATED)
        return (check(answer, Failure.UNKNOWN) as? JsonPrimitive)?.contentOrNull
    }

    suspend fun sendCode(email: String) {
        check(send("/auth/v1/otp", buildJsonObject { put("email", email); put("create_user", true) }), Failure.HOME_EMAIL)
    }

    suspend fun verify(email: String, code: String): Session =
        session(check(send("/auth/v1/verify", buildJsonObject { put("type", "email"); put("email", email); put("token", code) }), Failure.HOME_CODE)).also { current = it }

    suspend fun call(session: Session, name: String, args: JsonObject): JsonElement? {
        var now = if (session.expires - EARLY < System.currentTimeMillis()) renew(session) else session
        var answer = send("/rest/v1/rpc/$name", args, now.access)
        if (answer.status == 401) {
            now = renew(now)
            answer = send("/rest/v1/rpc/$name", args, now.access)
            if (answer.status == 401) throw SeanceError(Failure.HOME_EXPIRED)
        }
        return check(answer, Failure.UNKNOWN)
    }

    suspend fun logout(session: Session) { send("/auth/v1/logout?scope=local", JsonObject(emptyMap()), session.access) }
}

enum class HomeState { /** Absent de cette version. */ OFF, OUT, WAITING, ACCEPTED, REFUSED, EXPIRED, FULL, ON }

data class HomeDevice(val id: String, val name: String, val platform: String, val here: Boolean, val seen: Long)
data class HomeMember(val email: String, val limit: Int, val admin: Boolean, val devices: List<HomeDevice>)
data class HomeRequest(val email: String, val at: Long)

/** `missing` : absente de cette télé ; sinon, déjà là mais pas remise à jour. Deux sources peuvent porter le même nom. */
data class Unreceived(val name: String, val failure: Failure, val missing: Boolean, val detail: String? = null)

data class HomeStatus(
    val state: HomeState = HomeState.OFF,
    val email: String = "",
    val admin: Boolean = false,
    val limit: Int = 0,
    val devices: List<HomeDevice> = emptyList(),
    val members: List<HomeMember> = emptyList(),
    val requests: List<HomeRequest> = emptyList(),
    /** Ce que contient l'espace ; null : pas encore lu. */
    val sharedKey: Boolean? = null,
    val sharedSources: Int = 0,
    /** Sources de cette télé qui viennent du foyer. */
    val managed: Set<Long> = emptySet(),
    val failed: List<Unreceived> = emptyList(),
    val error: Failure? = null,
    val syncedAt: Long? = null,
    val busy: Boolean = false
)

/** Ce que le foyer peut lire et changer sur cet appareil. */
interface HomeHost {
    val deviceName: String
    suspend fun read(): String?
    suspend fun write(text: String?)
    fun nameOf(input: SourceInput): String
    suspend fun sources(): List<Pair<Long, SourceInput>>
    suspend fun importSource(id: Long?, input: SourceInput)
    suspend fun removeSource(id: Long)
    fun readKey(): String?
    suspend fun useKey(key: String)
    suspend fun dropKey()
    /** Un film est en cours : une seconde connexion au fournisseur pourrait le couper. */
    fun playing(): Boolean
}

private const val EVERY = 5 * 60_000L
/** Quand un import occupe la place. */
private const val SOON = 5000L
/** Une source en échec n'est pas redemandée sans cesse à son fournisseur. */
private const val RETRY_AFTER = 60 * 60_000L
private const val WRITES = 5

/** Relie cette télé à l'espace du foyer. Tout s'exécute sur un seul fil, celui de `scope`. */
class Foyer(url: String, key: String, http: OkHttpClient, private val host: HomeHost, private val scope: CoroutineScope, /** Aux essais seulement : accepte un service sans HTTPS. */ trial: Boolean = false) {
    @Serializable
    private data class Saved(
        val email: String, val device: String,
        /** null : la connexion a expiré, il faut un nouveau code par e-mail. */
        val session: Session? = null,
        /** Faux tant que toutes les places de l'adresse sont prises. */
        val joined: Boolean = false,
        /** Demande d'accès : pas encore de réponse, acceptée (un code peut partir) ou refusée. */
        val asked: HomeState? = null,
        val admin: Boolean = false,
        val common: Common = Common(),
        val removed: Set<String> = emptySet(),
        /** Identifiant dans l'espace des sources qui y sont écrites autrement qu'ici. */
        val alias: Map<String, String> = emptyMap()
    )
    private class Broken(val name: String, val failure: Failure, val missing: Boolean, val at: Long, val detail: String? = null)

    private val service = url.trimEnd('/').takeIf { it.isNotEmpty() }?.let {
        require(trial || it.toHttpUrlOrNull()?.isHttps == true) { "Le service du foyer doit être en HTTPS." }
        HomeService(it, key, http) { session -> change { copy(session = session) } }
    }
    val enabled: Boolean get() = service != null

    private var saved: Saved? = null
    private val loading = Mutex()
    private var loaded = false
    private var seen = HomeStatus()
    private var running: Job? = null
    private var again = false
    private var forced = false
    private var error: Failure? = null
    private var timer: Job? = null
    private val failed = LinkedHashMap<String, Broken>()
    private val state = MutableStateFlow<HomeStatus?>(null)
    /** null : pas encore lu. */
    val status: StateFlow<HomeStatus?> get() = state

    private suspend fun load() = loading.withLock {
        if (loaded) return@withLock
        saved = host.read()?.let { runCatching { json.decodeFromString(Saved.serializer(), it) }.getOrNull() }
        loaded = true
        changed()
    }
    private suspend fun persist() = host.write(saved?.let { json.encodeToString(Saved.serializer(), it) })
    private suspend fun change(action: Saved.() -> Saved) {
        saved = saved?.action() ?: return
        persist()
    }

    private fun changed() {
        val mine = saved
        state.value = seen.copy(
            state = when {
                service == null -> HomeState.OFF
                mine == null -> HomeState.OUT
                mine.asked != null -> mine.asked
                mine.session == null -> HomeState.EXPIRED
                mine.joined -> HomeState.ON
                else -> HomeState.FULL
            },
            email = mine?.email ?: "", admin = mine?.admin ?: false, error = error, busy = running != null,
            failed = failed.values.map { Unreceived(it.name, it.failure, it.missing, it.detail) }
        )
    }

    private suspend fun call(name: String, args: JsonObject = JsonObject(emptyMap())): JsonElement? {
        val session = saved?.session ?: throw SeanceError(Failure.HOME_EXPIRED)
        return service!!.call(session, name, args)
    }

    private fun nameOf(input: SourceInput): String = saved?.alias?.get(plain(input)) ?: idOf(input)

    private suspend fun local(): Pair<Map<String, Long>, Space> {
        val list = host.sources().map { (id, input) -> Triple(nameOf(input), id, input) }
        return list.associate { it.first to it.second } to Space(host.readKey(), list.associate { it.first to it.third })
    }

    /**
     * L'accès prend fin : un membre rend ce qui vient du foyer, et garde ce qu'il a ajouté lui-même.
     * L'administrateur garde tout : si la base disparaît, son appareil reste la dernière copie.
     */
    private suspend fun leave() {
        val mine = saved
        if (mine != null && !mine.admin) {
            val (ids, space) = local()
            for ((id, source) in ids) if (id in mine.common.sources) host.removeSource(source)
            if (space.key != null && markOf(space.key) == mine.common.key) host.dropKey()
        }
        saved = null
        seen = HomeStatus()
        failed.clear()
        persist()
    }

    /** Prend une place pour cette télé. */
    private suspend fun join() {
        val joined = try {
            call("arriver", buildJsonObject { put("id", saved!!.device); put("nom", host.deviceName); put("plateforme", "tv") })
            true
        } catch (failure: SeanceError) {
            if (failure.failure != Failure.HOME_FULL) throw failure
            false
        }
        change { copy(joined = joined) }
    }

    private fun devices(raw: JsonObject?, key: String): List<HomeDevice> = raw.objects(key).map {
        HomeDevice(it.text("id").orEmpty(), it.text("nom").orEmpty(), it.text("plateforme").orEmpty(), it.text("ici") == "true", it.number("vu")?.toLong() ?: 0)
    }

    private suspend fun sync(force: Boolean) {
        if (!saved!!.joined) join()
        val now = call("etat").obj
        if (saved!!.joined && now.text("relie") != "true") throw SeanceError(Failure.HOME_REMOVED)
        seen = seen.copy(
            limit = now.int("limite") ?: 0, devices = devices(now, "appareils"),
            members = now.objects("membres").map { HomeMember(it.text("email").orEmpty(), it.int("limite") ?: 1, it.text("admin") == "true", devices(it, "appareils")) },
            requests = now.objects("demandes").map { HomeRequest(it.text("email").orEmpty(), it.number("faite")?.toLong() ?: 0) }
        )
        change { copy(admin = now.text("admin") == "true") }
        if (!saved!!.joined) return
        var tries = 0
        while (true) {
            val read = call("lire").obj
            val remote = readSpace(read.text("contenu"))
            change { copy(alias = remote.sources.entries.associate { (id, input) -> plain(input) to id }) }
            val (ids, here) = local()
            // Demandée exprès, la clé revient même si elle avait été retirée d'ici.
            if (force && here.key == null) change { copy(common = common.copy(key = null)) }
            val mine = saved!!
            val plan = merge(mine.admin, here, remote, mine.common, mine.removed)
            if (mine.admin && !sameSpace(plan.next, remote)) {
                val written = call("ecrire", buildJsonObject { put("contenu", writeSpace(plan.next)); put("lue", read.int("version") ?: 0) })
                if ((written as? JsonPrimitive)?.booleanOrNull != true) {
                    if (tries++ >= WRITES) throw SeanceError(Failure.HOME_OFFLINE)
                    continue
                }
            }
            change {
                val shared = common.sources + here.sources.filterKeys { it in plan.next.sources && it !in plan.bring }.mapValues { markOf(it.value) }
                copy(
                    removed = removed - mine.removed,
                    common = Common(
                        if (here.key != null && here.key == plan.next.key) markOf(here.key) else common.key,
                        shared.filterKeys { it !in mine.removed && (it in here.sources || it in remote.sources) }
                    )
                )
            }
            seen = seen.copy(sharedKey = plan.next.key != null, sharedSources = plan.next.sources.size, managed = ids.filterKeys { it in plan.next.sources }.values.toSet())
            changed()
            apply(plan, ids, force)
            seen = seen.copy(managed = local().first.filterKeys { it in plan.next.sources }.values.toSet())
            return
        }
    }

    private suspend fun mark(id: String, input: SourceInput) = change { copy(common = common.copy(sources = common.sources + (id to markOf(input)))) }

    private suspend fun apply(plan: Plan, ids: Map<String, Long>, force: Boolean) {
        if (plan.key != null) {
            host.useKey(plan.key)
            change { copy(common = common.copy(key = markOf(plan.key))) }
        }
        for (id in plan.drop) {
            host.removeSource(ids.getValue(id))
            change { copy(common = common.copy(sources = common.sources - id)) }
        }
        failed.keys.retainAll(plan.bring.toSet())
        val email = saved?.email
        for (id in plan.bring) {
            if (saved?.email != email) return
            if (host.playing()) return
            val before = failed[id]
            if (before != null && !force && System.currentTimeMillis() - before.at < RETRY_AFTER) continue
            val input = plan.next.sources.getValue(id)
            try {
                // Nouvelle, elle est notée avant : si l'app se ferme juste après l'import, on sait encore qu'elle vient du foyer.
                // Déjà là, seulement après : un échec ne doit pas faire passer l'ancien mot de passe pour le nouveau.
                if (id !in ids) mark(id, input)
                host.importSource(ids[id], input)
                mark(id, input)
                failed -= id
            } catch (failure: SeanceError) {
                // Un import en cours : on repassera, ce n'est pas un échec.
                if (failure.failure == Failure.BUSY) return schedule(SOON)
                failed[id] = Broken(host.nameOf(input), failure.failure, id !in ids, System.currentTimeMillis(), failure.detail)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // Une source qui échoue autrement ne doit pas priver la télé des suivantes.
                failed[id] = Broken(host.nameOf(input), Failure.UNKNOWN, id !in ids, System.currentTimeMillis())
            }
            changed()
        }
    }

    private fun schedule(wait: Long) {
        timer?.cancel()
        timer = scope.launch {
            delay(wait)
            // Hors du minuteur : la synchronisation le reprogramme, et s'interromprait elle-même.
            scope.launch { refresh() }
        }
    }

    /** Où en est la demande d'accès ? */
    private suspend fun poll() {
        val email = saved!!.email
        schedule(EVERY)
        var answer: String? = null
        error = try {
            answer = service!!.ask(email)
            null
        } catch (failure: SeanceError) {
            failure.failure
        }
        if (saved?.email != email || saved?.asked == null) return
        if (answer != null) change { copy(asked = if (answer == "invite") HomeState.ACCEPTED else if (answer == "refuse") HomeState.REFUSED else HomeState.WAITING) }
        changed()
    }

    /** Une seule synchronisation à la fois ; une demande arrivée entre-temps en relance une. */
    suspend fun refresh(force: Boolean = false) {
        load()
        if (service == null) return
        if (saved?.asked != null) return poll()
        if (saved?.session == null) return
        forced = forced || force
        running?.let {
            again = true
            return it.join()
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            do {
                again = false
                val now = forced
                forced = false
                schedule(EVERY)
                changed()
                try {
                    sync(now)
                    error = null
                    if (saved?.joined == true) seen = seen.copy(syncedAt = System.currentTimeMillis())
                } catch (failure: SeanceError) {
                    error = failure.failure
                    if (error == Failure.HOME_EXPIRED) change { copy(session = null) }
                    if (error == Failure.HOME_REMOVED || error == Failure.HOME_UNINVITED) leave()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    // Mémoire pleine, réponse inattendue : on repassera.
                    error = Failure.UNKNOWN
                }
            } while (again && saved?.session != null)
            running = null
            changed()
        }
        running = job
        job.join()
    }

    /** L'app passe en arrière-plan. */
    fun pause() { timer?.cancel() }

    /** Attend la fin de la synchronisation en cours avant de changer de compte. */
    private suspend fun quiet() {
        load()
        timer?.cancel()
        running?.join()
        timer?.cancel()
    }

    private suspend fun act(name: String, args: JsonObject) {
        load()
        call(name, args)
        refresh()
    }

    private fun start(email: String) = Saved(email, UUID.randomUUID().toString())
    private fun tidy(email: String): String = email.trim().lowercase()

    /** Vrai si un code est parti ; faux si l'adresse attend d'abord l'accord de l'administrateur. */
    suspend fun sendCode(typed: String): Boolean {
        val email = tidy(typed)
        val answer = service!!.ask(email)
        if (answer == "invite") {
            service.sendCode(email)
            error = null
            changed()
            return true
        }
        quiet()
        if (saved != null && saved?.asked == null) leave()
        saved = start(email).copy(asked = if (answer == "refuse") HomeState.REFUSED else HomeState.WAITING)
        error = null
        persist()
        changed()
        schedule(EVERY)
        return false
    }

    suspend fun verify(typed: String, code: String) {
        val email = tidy(typed)
        val session = service!!.verify(email, code.filter { it.isDigit() })
        quiet()
        val known = saved?.takeIf { it.email == email }
        // Changement d'adresse : ce que l'ancienne apportait s'en va avec elle.
        if (known == null && saved != null) leave()
        saved = (known ?: start(email)).copy(session = session, asked = null)
        error = null
        try {
            join()
        } catch (failure: SeanceError) {
            if (failure.failure == Failure.HOME_UNINVITED) leave()
            else {
                saved = known?.copy(session = null)
                persist()
            }
            changed()
            throw failure
        }
        changed()
        scope.launch { refresh(true) }
    }

    suspend fun invite(email: String, limit: Int) = act("inviter", buildJsonObject { put("email", tidy(email)); put("limite", limit) })
    suspend fun refuse(email: String) = act("refuser", buildJsonObject { put("email", email) })
    suspend fun exclude(email: String) = act("exclure", buildJsonObject { put("email", email) })
    suspend fun disconnect(device: String) = act("retirer", buildJsonObject { put("id", device) })

    suspend fun signOut() {
        quiet()
        saved?.session?.let { session ->
            // Sans réseau, la télé quitte quand même le foyer.
            orElse(Unit) { call("retirer", buildJsonObject { put("id", saved!!.device) }); Unit }
            orElse(Unit) { service!!.logout(saved?.session ?: session) }
        }
        error = null
        leave()
        changed()
    }

    /** À appeler avant de retirer la source d'ici : une synchronisation entre les deux la ferait revenir. */
    suspend fun sourceRemoved(input: SourceInput) {
        load()
        if (saved?.admin == true) change { copy(removed = removed + nameOf(input)) }
    }

    suspend fun sourceAdded(input: SourceInput) {
        load()
        if (saved == null) return
        val id = nameOf(input)
        change { copy(removed = removed - id) }
        failed -= id
        scope.launch { refresh() }
    }

    /** Avant d'effacer les sources d'ici : elles doivent pouvoir revenir du foyer. */
    suspend fun settle() = quiet()
}
