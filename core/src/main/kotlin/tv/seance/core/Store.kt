package tv.seance.core

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.time.LocalDate

/**
 * sources : ce que l'utilisateur a ajouté (réglages chiffrés).
 * works   : un nom distinct à rapprocher ; il porte le résultat, qui survit donc aux réimports.
 * items   : les éléments d'une source, rattachés à leur œuvre.
 * titles  : les fiches TMDB. Plusieurs œuvres (VF, 4K…) peuvent mener à la même. `owned` : on la possède vraiment ;
 *           la colonne est tenue à jour à chaque écriture, car une télé recalcule lentement.
 * opinions : « Ma liste », « J'aime » et « Pas pour moi ». Gardées même si le titre quitte la bibliothèque.
 * progress : où l'on en est, par film ou épisode (saison et épisode à 0 pour un film).
 * episodes : épisodes connus des séries ouvertes ou suivies, et depuis quand.
 */
private val SCHEMA = """
  CREATE TABLE sources (id INTEGER PRIMARY KEY, name TEXT NOT NULL, sealed BLOB NOT NULL, imported_at INTEGER NOT NULL);
  CREATE TABLE works (
    id INTEGER PRIMARY KEY, type TEXT NOT NULL, name TEXT NOT NULL, year INTEGER NOT NULL, provider_id INTEGER,
    status TEXT NOT NULL DEFAULT 'PENDING', manual INTEGER NOT NULL DEFAULT 0, score REAL,
    tmdb_id INTEGER, search TEXT NOT NULL, added INTEGER, present INTEGER NOT NULL DEFAULT 1, recent INTEGER NOT NULL DEFAULT 0, clue TEXT,
    UNIQUE (type, name, year)
  );
  CREATE TABLE items (
    source_id INTEGER NOT NULL REFERENCES sources ON DELETE CASCADE,
    type TEXT NOT NULL, ref TEXT NOT NULL, work_id INTEGER NOT NULL REFERENCES works,
    PRIMARY KEY (source_id, type, ref)
  ) WITHOUT ROWID;
  CREATE TABLE titles (
    type TEXT NOT NULL, tmdb_id INTEGER NOT NULL, title TEXT NOT NULL, sort_title TEXT NOT NULL, search TEXT NOT NULL,
    overview TEXT NOT NULL, poster TEXT, backdrop TEXT, date TEXT, rating REAL,
    votes INTEGER NOT NULL DEFAULT 0, popularity REAL NOT NULL DEFAULT 0,
    collection_id INTEGER, collection_name TEXT, complete INTEGER NOT NULL DEFAULT 0, owned INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (type, tmdb_id)
  );
  CREATE TABLE title_genres (
    type TEXT NOT NULL, genre_id INTEGER NOT NULL, tmdb_id INTEGER NOT NULL,
    PRIMARY KEY (type, genre_id, tmdb_id),
    FOREIGN KEY (type, tmdb_id) REFERENCES titles ON DELETE CASCADE
  ) WITHOUT ROWID;
  CREATE TABLE opinions (
    type TEXT NOT NULL, tmdb_id INTEGER NOT NULL, listed INTEGER NOT NULL, taste TEXT, at INTEGER NOT NULL,
    PRIMARY KEY (type, tmdb_id)
  ) WITHOUT ROWID;
  CREATE TABLE progress (
    type TEXT NOT NULL, tmdb_id INTEGER NOT NULL, season INTEGER NOT NULL, episode INTEGER NOT NULL,
    position REAL NOT NULL, duration REAL NOT NULL, done INTEGER NOT NULL, hidden INTEGER NOT NULL DEFAULT 0,
    version TEXT NOT NULL, at INTEGER NOT NULL,
    PRIMARY KEY (type, tmdb_id, season, episode)
  ) WITHOUT ROWID;
  CREATE TABLE episodes (
    tmdb_id INTEGER NOT NULL, season INTEGER NOT NULL, episode INTEGER NOT NULL, since INTEGER NOT NULL,
    PRIMARY KEY (tmdb_id, season, episode)
  ) WITHOUT ROWID;
  CREATE INDEX works_tmdb ON works (type, tmdb_id, status);
  CREATE INDEX works_state ON works (status, present, recent DESC, id);
  CREATE INDEX works_clue ON works (clue, type) WHERE clue IS NOT NULL;
  CREATE INDEX items_work ON items (work_id);
  CREATE INDEX genres_title ON title_genres (type, tmdb_id);
  CREATE INDEX titles_popularity ON titles (popularity DESC, tmdb_id) WHERE owned = 1;
  CREATE INDEX titles_date ON titles (type, date DESC) WHERE owned = 1;
  CREATE VIEW owned AS SELECT * FROM titles WHERE owned = 1;
"""
private const val VERSION = 2

/** Le générique ne se regarde pas toujours. */
private const val WATCHED = 0.93
/** Ouvert par erreur, ou juste pour voir. */
private const val MIN_POSITION = 30
private const val DAY = 86_400_000L
private const val FRESH_FOR = 60 * DAY
private const val FOLLOWED = 40
private const val CONTINUE = 20
private val BRACKET_YEAR = Regex("\\((20\\d{2})\\)")

private fun order(sort: Sort): String = when (sort) {
    Sort.POPULARITY -> "popularity DESC, tmdb_id"
    // Une sortie annoncée ne passe pas devant les vraies nouveautés.
    Sort.DATE -> "date IS NULL OR date > '${LocalDate.now()}', date DESC, tmdb_id"
    // Moyenne pondérée : un 9/10 donné par 25 personnes ne bat pas un 8,5 donné par 20 000.
    Sort.RATING -> "rating IS NULL, (votes * rating + 500 * 6.5) / (votes + 500) DESC, tmdb_id"
    Sort.TITLE -> "sort_title, tmdb_id"
}

private fun like(search: String): String = normalize(search).let { if (it.isEmpty()) "%" else "%${it.replace(' ', '%')}%" }

/** Critères des rangées de suggestions. Un critère absent ne filtre rien. */
data class Pick(
    val type: MediaType = MediaType.MOVIE, val genres: List<Int> = emptyList(), val not: List<Int> = emptyList(),
    val from: String? = null, val to: String? = null, val minRating: Double? = null, val minVotes: Int? = null, val maxVotes: Int? = null,
    val sort: Sort = Sort.POPULARITY, val limit: Int = 80
)

data class Opinions(val listed: List<Title>, val liked: List<Title>, val disliked: Set<String>)
data class EpisodeProgress(val season: Int, val episode: Int, val progress: Progress, val at: Long)

/** Une ligne de résultat, lue par nom de colonne. */
class Record(private val statement: SQLiteStatement) {
    private val columns = statement.getColumnNames().withIndex().associate { (i, name) -> name to i }
    private fun at(name: String): Int = columns.getValue(name)
    fun has(name: String): Boolean = !statement.isNull(at(name))
    fun text(name: String): String = statement.getText(at(name))
    fun textOrNull(name: String): String? = if (has(name)) text(name) else null
    fun long(name: String): Long = statement.getLong(at(name))
    fun int(name: String): Int = long(name).toInt()
    fun double(name: String): Double = statement.getDouble(at(name))
    fun flag(name: String): Boolean = long(name) != 0L
    fun blob(name: String): ByteArray = statement.getBlob(at(name))
    fun type(): MediaType = MediaType.of(text("type"))
    fun title(): Title = Title(
        int("tmdb_id"), type(), text("title"), text("overview"), textOrNull("poster"), textOrNull("backdrop"), textOrNull("date"),
        if (has("rating")) double("rating") else null
    )
}

/** Toutes les lectures et écritures. N'est pas fait pour être appelé de deux fils à la fois : voir Library. */
class Store(path: String) {
    private val db: SQLiteConnection = BundledSQLiteDriver().open(path)

    init {
        db.execSQL("PRAGMA journal_mode = WAL")
        db.execSQL("PRAGMA synchronous = NORMAL")
        db.execSQL("PRAGMA foreign_keys = ON")
        db.execSQL("PRAGMA cache_size = -8000")
        val version = one("PRAGMA user_version") { it.long("user_version") }!!
        if (version < VERSION) transaction {
            if (version == 0L) SCHEMA.split(";\n").map { it.trim().removeSuffix(";") }.filter { it.isNotEmpty() }.forEach(db::execSQL)
            else {
                // Les indices se calculent ensuite, peu à peu : une grande liste bloquerait le démarrage.
                db.execSQL("ALTER TABLE works ADD COLUMN clue TEXT")
                db.execSQL("CREATE INDEX works_clue ON works (clue, type) WHERE clue IS NOT NULL")
            }
            db.execSQL("PRAGMA user_version = $VERSION")
        }
    }

    fun close() = db.close()

    private fun SQLiteStatement.bind(args: Array<out Any?>) = args.forEachIndexed { i, value ->
        when (value) {
            null -> bindNull(i + 1)
            is String -> bindText(i + 1, value)
            is Boolean -> bindLong(i + 1, if (value) 1 else 0)
            is Double -> bindDouble(i + 1, value)
            is Number -> bindLong(i + 1, value.toLong())
            is ByteArray -> bindBlob(i + 1, value)
            is MediaType -> bindText(i + 1, value.id)
            is Enum<*> -> bindText(i + 1, value.name)
            else -> error("type non géré")
        }
    }

    private fun <T> all(sql: String, vararg args: Any?, read: (Record) -> T): List<T> = db.prepare(sql).use { statement ->
        statement.bind(args)
        val record = Record(statement)
        buildList { while (statement.step()) add(read(record)) }
    }

    private fun <T> one(sql: String, vararg args: Any?, read: (Record) -> T): T? = db.prepare(sql).use { statement ->
        statement.bind(args)
        if (statement.step()) read(Record(statement)) else null
    }

    private fun count(sql: String, vararg args: Any?): Int = one("SELECT COUNT(*) AS n FROM $sql", *args) { it.int("n") }!!
    private fun run(sql: String, vararg args: Any?) = db.prepare(sql).use { it.bind(args); it.step(); Unit }

    private fun <T> transaction(action: () -> T): T {
        db.execSQL("BEGIN")
        return try {
            action().also { db.execSQL("COMMIT") }
        } catch (error: Throwable) {
            db.execSQL("ROLLBACK")
            throw error
        }
    }

    private fun settle() {
        // Les corrections manuelles sont gardées : elles resservent si la source revient.
        db.execSQL("UPDATE works SET present = id IN (SELECT work_id FROM items)")
        db.execSQL("DELETE FROM works WHERE manual = 0 AND present = 0")
        db.execSQL("DELETE FROM titles WHERE NOT EXISTS (SELECT 1 FROM works w WHERE w.type = titles.type AND w.tmdb_id = titles.tmdb_id)")
        db.execSQL("UPDATE titles SET owned = $OWNED")
    }

    fun saveImport(id: Long?, name: String, sealed: ByteArray, items: List<ImportedItem>, now: Long = System.currentTimeMillis()): Long = transaction {
        val source = if (id == null) {
            one("INSERT INTO sources (name, sealed, imported_at) VALUES (?, ?, ?) RETURNING id", name, sealed, now) { it.long("id") }!!
        } else {
            // Le foyer peut avoir changé le mot de passe.
            run("UPDATE sources SET imported_at = ?, sealed = ? WHERE id = ?", now, sealed, id)
            run("DELETE FROM items WHERE source_id = ?", id)
            id
        }
        // L'année 0 représente « inconnue » : NULL ne serait pas pris en compte par la contrainte d'unicité.
        db.prepare(
            """INSERT INTO works (type, name, year, provider_id, search, added, recent) VALUES (?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (type, name, year) DO UPDATE SET
                 provider_id = COALESCE(provider_id, excluded.provider_id), added = COALESCE(added, excluded.added)
               RETURNING id"""
        ).use { upsert ->
            db.prepare("INSERT OR REPLACE INTO items (source_id, type, ref, work_id) VALUES (?, ?, ?, ?)").use { link ->
                for (item in items) {
                    val recent = maxOf(item.year ?: 0, BRACKET_YEAR.find(item.name)?.groupValues?.get(1)?.toInt() ?: 0)
                    upsert.bind(arrayOf<Any?>(item.type, item.name, item.year ?: 0, item.providerId, normalize(item.name), item.added ?: now, recent))
                    upsert.step()
                    link.bind(arrayOf<Any?>(source, item.type, item.ref, upsert.getLong(0)))
                    link.step()
                    upsert.reset()
                    link.reset()
                }
            }
        }
        settle()
        source
    }

    fun removeSource(id: Long) = transaction {
        run("DELETE FROM sources WHERE id = ?", id)
        settle()
    }

    /** Les fiches encore utiles à une correction faite à la main restent, comme les avis et les reprises. */
    fun eraseSources() {
        transaction {
            db.execSQL("DELETE FROM items")
            db.execSQL("DELETE FROM sources")
            settle()
        }
        // Sans cela, les identifiants effacés resteraient dans le fichier, qui garderait sa taille.
        db.execSQL("VACUUM")
        one("PRAGMA wal_checkpoint(TRUNCATE)") {}
    }

    fun sealedSources(): List<Pair<Long, ByteArray>> = all("SELECT id, sealed FROM sources ORDER BY id") { it.long("id") to it.blob("sealed") }

    fun sourceTitles(): List<SourceTitles> = all(
        """SELECT i.source_id AS id, COUNT(DISTINCT CASE WHEN w.type = 'movie' THEN w.tmdb_id END) AS movies,
             COUNT(DISTINCT CASE WHEN w.type = 'tv' THEN w.tmdb_id END) AS series
           FROM items i JOIN works w ON w.id = i.work_id WHERE w.status = 'MATCHED' GROUP BY i.source_id"""
    ) { SourceTitles(it.long("id"), it.int("movies"), it.int("series")) }

    fun sealedSource(id: Long): Pair<String, ByteArray>? = one("SELECT name, sealed FROM sources WHERE id = ?", id) { it.text("name") to it.blob("sealed") }

    fun sources(): List<SourceInfo> = all(
        """SELECT s.id, s.name, s.imported_at,
             (SELECT COUNT(*) FROM items WHERE source_id = s.id AND type = 'movie') AS movies,
             (SELECT COUNT(*) FROM items WHERE source_id = s.id AND type = 'tv') AS series
           FROM sources s ORDER BY s.id"""
    ) { SourceInfo(it.long("id"), it.text("name"), it.long("imported_at"), it.int("movies"), it.int("series")) }

    fun counts(): Map<MatchStatus, Int> =
        all("SELECT status, COUNT(*) AS n FROM works WHERE present = 1 GROUP BY status") { MatchStatus.valueOf(it.text("status")) to it.int("n") }.toMap()

    fun toEnrich(): Int = count("owned WHERE complete = 0")

    /** Les plus récents d'abord, films et séries en alternance : les deux rubriques se remplissent ensemble. */
    fun pending(limit: Int): List<Work> {
        val (films, series) = MediaType.entries.map { pending(it, limit) }
        return (0 until limit).flatMap { listOfNotNull(films.getOrNull(it), series.getOrNull(it)) }.take(limit)
    }

    private fun pending(type: MediaType, limit: Int): List<Work> = all(
        "SELECT * FROM works WHERE status = 'PENDING' AND present = 1 AND type = ? ORDER BY recent DESC, id LIMIT ?", type, limit
    ) { r -> Work(r.long("id"), r.type(), r.text("name"), r.int("year").takeIf { it > 0 }, if (r.has("provider_id")) r.int("provider_id") else null) }

    /** Titres reconnus avant que les indices existent. */
    fun withoutClue(limit: Int): List<Work> = all("SELECT * FROM works WHERE clue IS NULL AND status = 'MATCHED' AND manual = 0 LIMIT ?", limit) { r ->
        Work(r.long("id"), r.type(), r.text("name"), r.int("year").takeIf { it > 0 }, null)
    }

    fun saveClues(clues: List<Pair<Long, String>>) = transaction { for ((id, clue) in clues) run("UPDATE works SET clue = ? WHERE id = ?", clue, id) }

    /**
     * Reprend la fiche trouvée pour le même titre écrit autrement, souvent dans une autre source, sans la redemander à TMDB.
     * Rend ce qui reste à chercher. Au moindre doute (homonymes, correction à la main, identifiant contraire), on cherche.
     */
    fun adoptTwins(works: List<Work>): List<Work> = transaction {
        works.filter { work ->
            val twins = all(
                """SELECT t.tmdb_id AS id, MAX(t.score) AS score FROM works w JOIN works t ON t.type = w.type AND t.clue = w.clue
                   WHERE w.id = ? AND w.clue <> '' AND t.id <> w.id AND t.status = 'MATCHED' AND t.manual = 0
                     AND (w.provider_id IS NULL OR w.provider_id = t.tmdb_id) AND (t.provider_id IS NULL OR w.clue NOT LIKE '%|')
                   GROUP BY t.tmdb_id LIMIT 2""", work.id
            ) { it.int("id") to it.double("score") }
            val (id, score) = twins.singleOrNull() ?: return@filter true
            run("UPDATE works SET status = 'MATCHED', score = ?, tmdb_id = ? WHERE id = ? AND manual = 0", score, id, work.id)
            run("UPDATE titles SET owned = $OWNED WHERE type = ? AND tmdb_id = ?", work.type, id)
            false
        }
    }

    /** Fiches sans genre d'abord : elles manquent aux pages, les autres n'attendent que leur saga. */
    fun incomplete(limit: Int): List<Pair<MediaType, Int>> = all(
        "SELECT type, tmdb_id FROM owned WHERE complete = 0 ORDER BY popularity > 0, popularity DESC LIMIT ?", limit
    ) { it.type() to it.int("tmdb_id") }

    fun markComplete(type: MediaType, id: Int) = run("UPDATE titles SET complete = 1 WHERE type = ? AND tmdb_id = ?", type, id)

    fun saveTitle(record: TitleRecord) {
        val t = record.title
        run(
            """INSERT INTO titles (type, tmdb_id, title, sort_title, search, overview, poster, backdrop, date, rating, votes,
                 popularity, collection_id, collection_name, complete)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (type, tmdb_id) DO UPDATE SET
                 title = excluded.title, sort_title = excluded.sort_title, search = excluded.search, overview = excluded.overview,
                 poster = excluded.poster, backdrop = excluded.backdrop, date = excluded.date, rating = excluded.rating,
                 votes = excluded.votes, popularity = excluded.popularity,
                 collection_id = COALESCE(excluded.collection_id, collection_id),
                 collection_name = COALESCE(excluded.collection_name, collection_name),
                 complete = MAX(complete, excluded.complete)""",
            t.type, t.id, t.title, sortTitle(t.title), "${normalize(t.title)} ${normalize(record.originalTitle)}", t.overview, t.poster,
            t.backdrop, t.date, t.rating, record.votes, record.popularity, record.collection?.first, record.collection?.second, record.complete
        )
        run("DELETE FROM title_genres WHERE type = ? AND tmdb_id = ?", t.type, t.id)
        for (genre in record.genres) run("INSERT OR IGNORE INTO title_genres (type, genre_id, tmdb_id) VALUES (?, ?, ?)", t.type, genre, t.id)
    }

    /** Plusieurs résultats dans une même écriture : une mémoire de télé est lente à chaque validation. */
    fun saveMatches(results: List<Pair<Long, MatchResult>>, manual: Boolean = false) = transaction {
        for ((work, result) in results) {
            result.title?.let(::saveTitle)
            val before = one("SELECT type, tmdb_id FROM works WHERE id = ?", work) { r -> r.type() to if (r.has("tmdb_id")) r.int("tmdb_id") else null } ?: continue
            run(
                "UPDATE works SET status = ?, manual = ?, score = ?, tmdb_id = ? WHERE id = ? AND (manual = 0 OR ?)",
                result.status, manual, result.score, result.title?.title?.id, work, manual
            )
            for (id in setOfNotNull(before.second, result.title?.title?.id)) run("UPDATE titles SET owned = $OWNED WHERE type = ? AND tmdb_id = ?", before.first, id)
        }
    }

    fun saveTitles(records: List<TitleRecord>) = transaction { records.forEach(::saveTitle) }

    fun workType(id: Long): MediaType? = one("SELECT type FROM works WHERE id = ?", id) { it.type() }

    /** Noms dont la correspondance reste à confirmer ou à trouver, les plus connus d'abord. */
    fun entries(status: MatchStatus, limit: Int): List<LibraryEntry> = all(
        """SELECT w.id AS work_id, w.name, w.type AS work_type, t.* FROM works w LEFT JOIN titles t ON t.type = w.type AND t.tmdb_id = w.tmdb_id
           WHERE w.status = ? AND w.present = 1 ORDER BY t.popularity DESC, w.id LIMIT ?""", status, limit
    ) { LibraryEntry(it.long("work_id"), MediaType.of(it.text("work_type")), it.text("name"), if (it.has("tmdb_id")) it.title() else null) }

    fun browse(q: Browse): BrowseResult {
        val conditions = mutableListOf("owned = 1")
        val args = mutableListOf<Any>()
        q.type?.let { conditions += "type = ?"; args += it }
        q.genre?.let { conditions += "(type, tmdb_id) IN (SELECT type, tmdb_id FROM title_genres WHERE genre_id = ?)"; args += it }
        if (normalize(q.search).isNotEmpty()) {
            conditions += "(search LIKE ? OR (type, tmdb_id) IN (SELECT type, tmdb_id FROM works WHERE status = 'MATCHED' AND search LIKE ?))"
            args += like(q.search)
            args += like(q.search)
        }
        val from = "titles WHERE ${conditions.joinToString(" AND ")}"
        return BrowseResult(
            count(from, *args.toTypedArray()),
            all("SELECT * FROM $from ORDER BY ${order(q.sort)} LIMIT ? OFFSET ?", *args.toTypedArray(), q.limit, q.offset) { it.title() }
        )
    }

    fun pick(p: Pick): List<Title> {
        val within = { ids: List<Int> -> "tmdb_id IN (SELECT tmdb_id FROM title_genres WHERE type = t.type AND genre_id IN (${ids.joinToString()}))" }
        val conditions = mutableListOf("owned = 1", "type = ?", "poster IS NOT NULL")
        val args = mutableListOf<Any>(p.type)
        if (p.genres.isNotEmpty()) conditions += within(p.genres)
        if (p.not.isNotEmpty()) conditions += "NOT ${within(p.not)}"
        for ((sql, value) in listOf("date >= ?" to p.from, "date <= ?" to p.to, "rating >= ?" to p.minRating, "votes >= ?" to p.minVotes, "votes <= ?" to p.maxVotes)) {
            if (value != null) { conditions += sql; args += value }
        }
        return all("SELECT * FROM titles t WHERE ${conditions.joinToString(" AND ")} ORDER BY ${order(p.sort)} LIMIT ?", *args.toTypedArray(), p.limit) { it.title() }
    }

    fun opinionOf(type: MediaType, id: Int): Opinion =
        one("SELECT listed, taste FROM opinions WHERE type = ? AND tmdb_id = ?", type, id) { Opinion(it.flag("listed"), it.textOrNull("taste")?.let(Taste::valueOf)) } ?: Opinion()

    fun setOpinion(type: MediaType, id: Int, opinion: Opinion) =
        if (opinion == Opinion()) run("DELETE FROM opinions WHERE type = ? AND tmdb_id = ?", type, id)
        else run("INSERT OR REPLACE INTO opinions (type, tmdb_id, listed, taste, at) VALUES (?, ?, ?, ?, ?)", type, id, opinion.listed, opinion.taste, System.currentTimeMillis())

    /** Titres possédés, le dernier avis d'abord. */
    fun opinions(): Opinions {
        val rows = all("SELECT t.*, o.listed, o.taste FROM opinions o JOIN owned t USING (type, tmdb_id) ORDER BY o.at DESC") {
            Triple(it.title(), it.flag("listed"), it.textOrNull("taste"))
        }
        val tasted = { taste: Taste -> rows.filter { it.third == taste.name }.map { it.first } }
        return Opinions(rows.filter { it.second }.map { it.first }, tasted(Taste.LIKE), tasted(Taste.DISLIKE).map { it.key }.toSet())
    }

    fun genres(type: MediaType): List<Int> =
        all("SELECT DISTINCT genre_id FROM owned JOIN title_genres USING (type, tmdb_id) WHERE type = ?", type) { it.int("genre_id") }

    /** Vide juste après un premier import, où tout aurait la même date. */
    fun recentlyAdded(limit: Int): List<Title> = all(
        """SELECT t.*, MAX(w.added) AS last FROM works w JOIN titles t ON t.type = w.type AND t.tmdb_id = w.tmdb_id
           WHERE w.status = 'MATCHED' AND w.present = 1 AND w.added > (SELECT MIN(added) + $DAY FROM works)
           GROUP BY t.type, t.tmdb_id ORDER BY last DESC, t.popularity DESC LIMIT ?""", limit
    ) { it.title() }

    /** Titres possédés du même type qui partagent le plus de genres. */
    fun alike(type: MediaType, id: Int, limit: Int): List<Title> = all(
        """SELECT t.*, COUNT(*) AS shared FROM title_genres mine
           JOIN title_genres other ON other.type = mine.type AND other.genre_id = mine.genre_id AND other.tmdb_id <> mine.tmdb_id
           JOIN titles t ON t.type = other.type AND t.tmdb_id = other.tmdb_id AND t.owned = 1
           WHERE mine.type = ? AND mine.tmdb_id = ? GROUP BY t.tmdb_id ORDER BY shared DESC, t.popularity DESC LIMIT ?""", type, id, limit
    ) { it.title() }

    private fun groups(): List<Group> {
        val picked = FRANCHISES.flatMap { it.titles }.joinToString(",") { key -> splitKey(key).let { (type, id) -> "('${type.id}',$id)" } }
        // La plupart des titres n'appartiennent à aucun univers : inutile de les lire.
        val members = all(
            """SELECT type, tmdb_id, collection_id, collection_name, popularity, backdrop FROM titles
               WHERE owned = 1 AND (collection_id IS NOT NULL OR (type, tmdb_id) IN (VALUES $picked))"""
        ) {
            Member("${it.text("type")}-${it.int("tmdb_id")}", if (it.has("collection_id")) it.int("collection_id") else null, it.textOrNull("collection_name"), it.double("popularity"), it.textOrNull("backdrop"))
        }
        return buildUniverses(members, FRANCHISES)
    }

    /** Où en sont les titres commencés. Une série est vue quand tous ses épisodes connus le sont. */
    private fun states(): Map<String, Seen> = all(
        """SELECT p.type, p.tmdb_id, SUM(p.done) AS done,
             CASE p.type WHEN 'tv' THEN (SELECT COUNT(*) FROM episodes e WHERE e.tmdb_id = p.tmdb_id) ELSE 1 END AS total
           FROM progress p GROUP BY p.type, p.tmdb_id"""
    ) { "${it.text("type")}-${it.int("tmdb_id")}" to if (it.int("total") > 0 && it.int("done") >= it.int("total")) Seen.SEEN else Seen.STARTED }.toMap()

    private fun card(g: Group, states: Map<String, Seen>, backdrop: String?): UniverseCard =
        UniverseCard(g.key, g.name, g.kind, g.members.size, backdrop, g.collections, g.franchise?.look, g.members.count { states[it.key] == Seen.SEEN })

    fun universes(): List<UniverseCard> {
        val all = groups()
        val states = states()
        val backdrops = pickBackdrops(all)
        return all.map { card(it, states, backdrops[it.key]) }
    }

    fun universe(key: String): Universe {
        val all = groups()
        val found = all.firstOrNull { it.key == key } ?: throw SeanceError(Failure.NOT_FOUND)
        val states = states()
        val items = found.members.mapNotNull { titleOf(it.key) }.sortedBy { it.date ?: "9999" }
        val keys = items.map { it.key }.toSet()
        val layout = layoutOf(STORIES[found.franchise?.id], items)
        val ordered = if (layout is UniverseLayout.Chapters) layout.chapters.map { it.title } + items else items
        val unseen = ordered.firstOrNull { states[it.key] != Seen.SEEN }
        return Universe(
            card(found, states, pickBackdrops(all)[key]), found.franchise?.id, states.filterKeys { it in keys },
            resumeList(Int.MAX_VALUE).firstOrNull { it.title.key in keys } ?: unseen?.let { ContinueItem(it, 0, 0) }, layout, items
        )
    }

    fun titleOf(key: String): Title? = splitKey(key).let { (type, id) -> one("SELECT * FROM titles WHERE type = ? AND tmdb_id = ?", type, id) { it.title() } }

    fun universesOf(key: String): List<UniverseCard> {
        val states = states()
        return groups().filter { g -> g.members.any { it.key == key } }.map { card(it, states, null) }
    }

    fun ownedAmong(keys: Collection<String>): Set<String> {
        if (keys.isEmpty()) return emptySet()
        val values = keys.joinToString(",") { key -> splitKey(key).let { (type, id) -> "('${type.id}',$id)" } }
        return all("SELECT type, tmdb_id FROM titles WHERE owned = 1 AND (type, tmdb_id) IN (VALUES $values)") { "${it.text("type")}-${it.int("tmdb_id")}" }.toSet()
    }

    fun versions(type: MediaType, id: Int): List<Version> = all(
        """SELECT w.id AS work_id, w.name, s.name AS source, s.id || '/' || MIN(i.ref) AS key FROM works w
           JOIN items i ON i.work_id = w.id JOIN sources s ON s.id = i.source_id
           WHERE w.type = ? AND w.tmdb_id = ? AND w.status = 'MATCHED' GROUP BY w.id, s.id ORDER BY w.name""", type, id
    ) { Version(it.text("key"), it.long("work_id"), it.text("name"), it.text("source")) }

    /** Version lue en dernier, si elle existe encore. */
    fun lastVersion(type: MediaType, id: Int): String? =
        one("SELECT version FROM progress WHERE type = ? AND tmdb_id = ? ORDER BY at DESC LIMIT 1", type, id) { it.text("version") }
            ?.takeIf { last -> versions(type, id).any { it.key == last } }

    fun progressOf(type: MediaType, id: Int): List<EpisodeProgress> =
        all("SELECT * FROM progress WHERE type = ? AND tmdb_id = ? ORDER BY at DESC", type, id) {
            EpisodeProgress(it.int("season"), it.int("episode"), Progress(it.double("position"), it.double("duration"), it.flag("done")), it.long("at"))
        }

    fun saveProgress(target: PlayTarget, version: String, position: Double, duration: Double) {
        if (duration <= 0 || position < MIN_POSITION) return
        val done = position / duration >= WATCHED
        run(
            "INSERT OR REPLACE INTO progress (type, tmdb_id, season, episode, position, duration, done, version, at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            target.type, target.id, target.season, target.episode, if (done) 0.0 else position, duration, done, version, System.currentTimeMillis()
        )
    }

    fun hideFromResume(type: MediaType, id: Int) = run("UPDATE progress SET hidden = 1 WHERE type = ? AND tmdb_id = ?", type, id)

    /** Au premier passage, tout l'existant garde la date du fournisseur : rien n'est « nouveau » par erreur. */
    fun saveEpisodes(id: Int, list: List<EpisodeStream>) = transaction {
        val known = count("episodes WHERE tmdb_id = ?", id) > 0
        for (e in list) run(
            "INSERT OR IGNORE INTO episodes (tmdb_id, season, episode, since) VALUES (?, ?, ?, ?)",
            id, e.season, e.episode, if (known) System.currentTimeMillis() else e.added ?: 0
        )
    }

    /** Séries commencées ou dans « Ma liste », les plus récentes d'abord. */
    fun followed(): List<Int> = all(
        """SELECT tmdb_id FROM (
             SELECT tmdb_id, at FROM progress WHERE type = 'tv' UNION ALL SELECT tmdb_id, at FROM opinions WHERE type = 'tv' AND listed = 1
           ) WHERE tmdb_id IN (SELECT tmdb_id FROM owned WHERE type = 'tv') GROUP BY tmdb_id ORDER BY MAX(at) DESC LIMIT $FOLLOWED"""
    ) { it.int("tmdb_id") }

    /** Titres commencés ou vus, les derniers d'abord. */
    fun watched(): List<Title> =
        all("SELECT t.*, MAX(p.at) AS last FROM progress p JOIN owned t USING (type, tmdb_id) GROUP BY t.type, t.tmdb_id ORDER BY last DESC") { it.title() }

    /** Dernier film ou épisode commencé de chaque titre, ou l'épisode d'après s'il est fini. */
    fun resumeList(limit: Int = CONTINUE): List<ContinueItem> = all(
        """SELECT t.*, p.season, p.episode, p.position, p.duration, p.done, p.hidden, MAX(p.at) AS last FROM progress p
           JOIN owned t USING (type, tmdb_id) GROUP BY t.type, t.tmdb_id ORDER BY last DESC"""
    ) { row ->
        val title = row.title()
        val season = row.int("season")
        val episode = row.int("episode")
        when {
            row.flag("hidden") -> null
            !row.flag("done") -> ContinueItem(title, season, episode, Progress(row.double("position"), row.double("duration"), false))
            title.type == MediaType.TV -> one(
                "SELECT season, episode FROM episodes WHERE tmdb_id = ? AND (season, episode) > (?, ?) ORDER BY season, episode LIMIT 1", title.id, season, episode
            ) { ContinueItem(title, it.int("season"), it.int("episode")) }
            else -> null
        }
    }.filterNotNull().take(limit)

    /** Séries suivies dont des épisodes sont arrivés depuis la dernière lecture, ou depuis l'ajout à « Ma liste ». */
    fun fresh(): List<ContinueItem> = followed().mapNotNull { id ->
        val since = one(
            """SELECT MAX(at) AS at FROM (
                 SELECT at FROM progress WHERE type = 'tv' AND tmdb_id = ? UNION ALL SELECT at FROM opinions WHERE type = 'tv' AND tmdb_id = ? AND listed = 1)""", id, id
        ) { it.long("at") }!!
        val found = all(
            """SELECT season, episode FROM episodes e WHERE tmdb_id = ? AND since > ? AND NOT EXISTS (
                 SELECT 1 FROM progress p WHERE p.type = 'tv' AND p.tmdb_id = e.tmdb_id AND p.season = e.season AND p.episode = e.episode
               ) ORDER BY season, episode""", id, maxOf(since, System.currentTimeMillis() - FRESH_FOR)
        ) { it.int("season") to it.int("episode") }
        found.firstOrNull()?.let { (season, episode) -> ContinueItem(titleOf("tv-$id")!!, season, episode, arrived = found.size) }
    }

    private companion object {
        const val OWNED = "EXISTS (SELECT 1 FROM works w WHERE w.type = titles.type AND w.tmdb_id = titles.tmdb_id AND w.status = 'MATCHED' AND w.present = 1)"
    }
}
