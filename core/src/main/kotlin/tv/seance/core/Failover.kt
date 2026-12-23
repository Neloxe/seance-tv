package tv.seance.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private const val TRIES = 3
private const val SOURCE_REST = 2 * 60_000L
private const val VERSION_REST = 10 * 60_000L

/** Une version à essayer. `rank` : écart avec celle choisie, 0 si elle est équivalente. */
data class Choice(val version: String, val rank: Int = 0) {
    val source: Long get() = sourceOf(version)
    val ref: String get() = version.substringAfter('/')
}

fun sourceOf(version: String): Long = version.substringBefore('/').toLong()

private val SPEAKS_FRENCH = Regex("(?i)\\b(?:MULTI|VFF?|VFQ|TRUEFRENCH|FRENCH|FR)\\b")
private val COUNTRY = Regex("^\\W*(EN|ENG|UK|US|DE|ES|IT|PT|BR|NL|AR|TR|PL|RU)\\s*[|\\]):]")
private val FINE = Regex("(?i)\\b(?:4K|UHD|2160p)\\b")
private val COARSE = Regex("(?i)\\b(?:720p|SD|480p|576p)\\b")

/** Langue annoncée dans le nom ; null si elle n'est pas dite. */
private fun languageOf(name: String): String? = when {
    name.contains("VOST", ignoreCase = true) -> "vost"
    SPEAKS_FRENCH.containsMatchIn(name) -> "fr"
    else -> COUNTRY.find(name)?.groupValues?.get(1)?.lowercase()
}
private fun qualityOf(name: String): Int = if (FINE.containsMatchIn(name)) 3 else if (COARSE.containsMatchIn(name)) 1 else 2

/** La version choisie, puis celles qui peuvent la remplacer : jamais dans une autre langue annoncée. */
fun candidatesFor(versions: List<Version>, chosen: String): List<Choice> {
    val main = versions.firstOrNull { it.key == chosen } ?: return listOf(Choice(chosen))
    val language = languageOf(main.name)
    val others = versions.mapNotNull { (key, _, name) ->
        val spoken = languageOf(name)
        if (key == chosen || language != null && spoken != null && language != spoken) null
        else Choice(key, (if (spoken == language) 0 else 10) + abs(qualityOf(name) - qualityOf(main.name)))
    }
    return listOf(Choice(chosen)) + others.sortedBy { it.rank }
}

/** Retient ce qui vient d'échouer, pour ne pas y revenir tout de suite. */
class Health(private val now: () -> Long = System::currentTimeMillis) {
    private val until = ConcurrentHashMap<String, Long>()

    fun failed(version: String, failure: Failure) {
        // Un fichier manquant ou illisible n'accuse pas toute la source.
        if (failure == Failure.STREAM_MISSING || failure == Failure.STREAM_FAILED) until[version] = now() + VERSION_REST
        else until["source ${sourceOf(version)}"] = now() + SOURCE_REST
    }

    private fun tired(c: Choice): Boolean = listOf(c.version, "source ${c.source}").any { (until[it] ?: 0) > now() }

    /** Ce qui vient d'échouer passe à la fin, sans être exclu. */
    fun order(list: List<Choice>): List<Choice> = list.filterNot(::tired) + list.filter(::tired)
}

/** Places libres d'une source ; `error` si elle est pleine, -1 si elle est à n'essayer qu'en dernier. */
class Room(val places: Int, val error: SeanceError? = null)

/** Essaie les versions l'une après l'autre. `last` : plus rien derrière, on peut insister. */
suspend fun <T : Any> firstWorking(candidates: List<Choice>, room: suspend (Choice) -> Room, attempt: suspend (Choice, last: Boolean) -> T): T {
    var queue = candidates
    var tries = 0
    var sorted = false
    val errors = LinkedHashMap<Choice, SeanceError>()
    val later = HashSet<Choice>()
    while (queue.isNotEmpty() && tries < TRIES) {
        val candidate = queue.first()
        queue = queue.drop(1)
        val found = room(candidate)
        if (found.error != null) errors[candidate] = found.error
        else if (found.places < 0 && queue.isNotEmpty() && candidate !in later) queue = queue + candidate
        else try {
            return attempt(candidate, ++tries >= TRIES || queue.isEmpty())
        } catch (error: SeanceError) {
            errors[candidate] = error
        }
        later += candidate
        if (!sorted && queue.size > 1) {
            sorted = true
            val known = coroutineScope { queue.map { c -> async { c to room(c) } }.awaitAll() }
            queue = known.sortedWith(compareBy({ (_, r) -> r.error != null || r.places < 0 }, { (c, _) -> c.rank }, { (_, r) -> -r.places })).map { it.first }
        }
    }
    throw errors[candidates.first()] ?: errors.values.firstOrNull() ?: SeanceError(Failure.STREAM_MISSING)
}

/** `own` : le fournisseur compte peut-être encore une lecture que Séance vient d'arrêter. */
fun Account.isFull(own: Boolean): Boolean = max != null && active != null && active - (if (own) 1 else 0) >= max

/** Cause probable d'un refus de lecture. */
fun refusalOf(account: Account?): SeanceError = SeanceError(
    when {
        account?.state == AccountState.EXPIRED -> Failure.ACCOUNT_EXPIRED
        account?.state == AccountState.REFUSED -> Failure.SOURCE_AUTH
        account?.isFull(false) == true -> Failure.STREAM_LIMIT
        else -> Failure.STREAM_REFUSED
    }, account = account
)
