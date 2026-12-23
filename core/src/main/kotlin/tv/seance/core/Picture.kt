package tv.seance.core

import kotlin.math.abs

/** Défaut d'image : CAM, filmé dans une salle ; DOUBT, rien ne le dit mais le film n'est sorti qu'au cinéma ; LOW, nettement sous la HD. */
enum class Picture(val label: String, val note: String) {
    CAM("Filmé en salle", "Cette version a été filmée dans une salle de cinéma."),
    DOUBT("Sans doute filmé en salle", "Ce film n’est sorti qu’au cinéma : l’image est sans doute filmée en salle."),
    LOW("Basse qualité", "Image en basse qualité.")
}

/** Sans équivoque, où que ce soit dans le nom. */
private val CAM = Regex("(?i)\\b(?:HD|HQ)?[ ._\\-]?CAM[ ._\\-]?RIP\\b|\\b(?:HD|HQ)[ ._\\-]?CAM\\b|\\bHD[ ._\\-]?(?:TS|TC)\\b|\\bTELE[ \\-]?(?:SYNC|CINE)\\b")
/** « CAM » et « TS » seuls : en capitales, et à la place d'une étiquette. « Cam » est aussi un film. */
private val CAM_TAG = Regex("[\\[(]\\s*(?:CAM|TS)\\s*[\\])]|(?:^|\\|)\\s*(?:CAM|TS)\\s*\\||\\b(?:19|20)\\d{2}\\b.*[\\s._|\\-](?:CAM|TS)(?![\\p{L}\\d])|\\p{Ll}.*[\\s._|\\-](?:CAM|TS)\\s*(?:$|[\\[(|\\-]|(?:19|20)\\d{2})")
private val CAM_CATEGORY = Regex("\\bCAM\\b")
private val LOW = Regex("(?i)\\b(?:SD|LQ|240p|360p|480p|576p|DVD-?RIP|DVD-?SCR|VHS-?RIP)\\b")
private val SHARP = Regex("(?i)\\b(?:720p|1080[pi]|1440p|2160p|F?HD|UHD|4K|8K)\\b")

/** Défaut d'image annoncé par le fournisseur ; null s'il ne dit rien. */
fun pictureOf(v: Version): Picture? = when {
    CAM in v.name || CAM_TAG in v.name || v.category?.let { CAM in it || CAM_CATEGORY in it } == true -> Picture.CAM
    LOW in v.name && SHARP !in v.name -> Picture.LOW
    else -> null
}

/** Copie tirée d'une vraie sortie, même si le film est encore en salle. */
private val GENUINE = Regex("(?i)\\b(?:WEB|WEB[ .\\-]?(?:DL|RIP)|BLU-?RAY|BD-?RIP|BR-?RIP|HD-?RIP|REMUX)\\b")

/** `low` : petite image déjà vue ; `inTheaters` : aucune vraie copie n'existe encore, même si le nom n'en dit rien. */
fun judge(v: Version, low: Boolean, inTheaters: Boolean): Picture? {
    val said = pictureOf(v)
    return if (said != Picture.CAM && inTheaters && v.name !in GENUINE) Picture.DOUBT else said ?: Picture.LOW.takeIf { low }
}

private operator fun Regex.contains(text: String): Boolean = containsMatchIn(text)

/** Nettement sous la HD. Un film en format large peut n'avoir que 536 lignes en 720p : la largeur compte aussi. */
fun isLow(width: Int, height: Int): Boolean = width in 1..1199 && height in 1..699

/** Un film capté en salle passe après toutes les autres images, mais avant une autre langue. */
private const val CAM_GAP = 4

/** Écart avec l'image voulue. */
internal fun pictureGap(name: String, picture: Picture?, ideal: Int): Int =
    if (picture == Picture.CAM) CAM_GAP else abs((if (picture == Picture.LOW) 0 else qualityOf(name)) - ideal)
