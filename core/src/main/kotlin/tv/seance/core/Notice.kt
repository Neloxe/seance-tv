package tv.seance.core

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

private const val SOON_DAYS = 14L
private const val STALE = 4 * 24 * 3600_000L

/** Ce qu'une source a répondu ; `account` null si elle ne dit rien de l'abonnement. */
class Checkup(val account: Account?, val down: Boolean = false)

/** SOON s'affiche en jaune, le reste en rouge. */
enum class Trouble { SOON, DOWN, EXPIRED, REFUSED, LATE }

/** `days` : jours avant la fin de l'abonnement, pour SOON seulement. */
data class Notice(val trouble: Trouble, val days: Int = 0)

/** Ce qu'il faut signaler d'une source ; null quand tout va bien, ou tant qu'elle n'a pas répondu. */
fun noticeOf(importedAt: Long, checkup: Checkup?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Notice? {
    val account = checkup?.account
    fun day(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    val left = account?.expires?.let { ChronoUnit.DAYS.between(day(now), day(it)) }
    return when {
        checkup?.down == true -> Notice(Trouble.DOWN)
        account?.state == AccountState.EXPIRED -> Notice(Trouble.EXPIRED)
        account?.state == AccountState.REFUSED -> Notice(Trouble.REFUSED)
        // Un raté d'un jour se rattrape seul. Au-delà, il faut le dire.
        now - importedAt > STALE -> Notice(Trouble.LATE)
        left != null && left <= SOON_DAYS -> Notice(Trouble.SOON, left.toInt().coerceAtLeast(0))
        else -> null
    }
}
