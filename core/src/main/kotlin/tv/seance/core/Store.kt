package tv.seance.core

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.time.LocalDate

/**
 * sources : ce que l'utilisateur a ajouté (réglages chiffrés).
 * works   : un nom distinct à rapprocher ; il porte le résultat, qui survit donc aux réimports. Un même nom peut revenir
 *           avec un autre identifiant du fournisseur : ce sont alors deux œuvres.
 *           MATCHED sans score : relié sur la foi de l'identifiant du fournisseur, à comparer au titre dès que la fiche arrive.
 *           PENDING avec un score : cet identifiant a paru douteux, une recherche complète tranchera.
 *           PENDING sans score : un nom sans identifiant, reconnu quand son titre se présente dans une page ou une recherche.
 * items   : les éléments d'une source, rattachés à leur œuvre, avec leur langue et leur catégorie.
 * titles  : les fiches TMDB déjà affichées. Plusieurs œuvres (VF, 4K…) peuvent mener à la même. `owned` : on la possède
 *           vraiment ; la colonne est tenue à jour à chaque écriture, car une télé recalcule lentement.
 * feeds   : jusqu'où les listes de TMDB ont été lues.
 * sagas, saga_films : toutes les sagas de TMDB, livrées avec l'app ; `saga_edition` dit lesquelles sont déjà écrites.
 * opinions : « Ma liste », « J'aime » et « Pas pour moi ». Gardées même si le titre quitte la bibliothèque.
 * progress : où l'on en est, par film ou épisode (saison et épisode à 0 pour un film).
 * episodes : épisodes connus des séries ouvertes ou suivies, et depuis quand.
 */
private const val WORKS = """(
    id INTEGER PRIMARY KEY, type TEXT NOT NULL, name TEXT NOT NULL, year INTEGER NOT NULL, provider_id INTEGER,
    status TEXT NOT NULL DEFAULT 'PENDING', manual INTEGER NOT NULL DEFAULT 0, score REAL,
    tmdb_id INTEGER, search TEXT NOT NULL, added INTEGER, present INTEGER NOT NULL DEFAULT 1, recent INTEGER NOT NULL DEFAULT 0, clue TEXT
  )"""
private const val ITEMS = """(
    source_id INTEGER NOT NULL REFERENCES sources ON DELETE CASCADE,
    type TEXT NOT NULL, ref TEXT NOT NULL, work_id INTEGER NOT NULL REFERENCES works, language TEXT, category TEXT,
    PRIMARY KEY (source_id, type, ref)
  ) WITHOUT ROWID"""
/** Arrivé avec la version 3. */
private const val SINCE_3 = """
  CREATE TABLE feeds (
    key TEXT PRIMARY KEY, page INTEGER NOT NULL, found INTEGER NOT NULL, barren INTEGER NOT NULL, done INTEGER NOT NULL, at INTEGER NOT NULL
  ) WITHOUT ROWID;
  CREATE TABLE sagas (id INTEGER PRIMARY KEY, name TEXT NOT NULL, backdrop TEXT, popularity REAL NOT NULL, logo TEXT);
  CREATE TABLE saga_films (film_id INTEGER PRIMARY KEY, saga_id INTEGER NOT NULL);
  CREATE TABLE saga_edition (edition TEXT NOT NULL);
  CREATE INDEX works_name ON works (type, name, year);
  CREATE INDEX works_tmdb ON works (type, tmdb_id, status);
  CREATE INDEX works_state ON works (status, present, recent DESC, id);
  CREATE INDEX works_clue ON works (type, clue);
  CREATE INDEX items_work ON items (work_id);
"""
private const val SCHEMA = """
  CREATE TABLE sources (id INTEGER PRIMARY KEY, name TEXT NOT NULL, sealed BLOB NOT NULL, imported_at INTEGER NOT NULL, reading INTEGER NOT NULL DEFAULT 0);
  CREATE TABLE works $WORKS;
  CREATE TABLE items $ITEMS;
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
    version TEXT NOT NULL, at INTEGER NOT NULL, picked INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (type, tmdb_id, season, episode)
  ) WITHOUT ROWID;
  CREATE TABLE episodes (
    tmdb_id INTEGER NOT NULL, season INTEGER NOT NULL, episode INTEGER NOT NULL, since INTEGER NOT NULL,
    PRIMARY KEY (tmdb_id, season, episode)
  ) WITHOUT ROWID;
  CREATE INDEX genres_title ON title_genres (type, tmdb_id);
  CREATE INDEX titles_popularity ON titles (popularity DESC, tmdb_id) WHERE owned = 1;
  CREATE INDEX titles_date ON titles (type, date DESC) WHERE owned = 1;
  CREATE VIEW owned AS SELECT * FROM titles WHERE owned = 1;
  $SINCE_3"""
private const val VERSION = 5

/** À augmenter quand on retient plus de choses d'une liste : les sources sont alors relues d'elles-mêmes. */
private const val READING = 2
/** Part de nouveautés au-delà de laquelle les listes de TMDB sont à relire en entier. */
private const val RENEWAL = 0.03
/** Votes à partir desquels un titre et une année identiques suffisent : un homonyme aussi connu serait très improbable. */
private const val KNOWN_VOTES = 100
private val ARTICLES = listOf("the", "le", "la", "les", "l")
private val LEADING = Regex("^(?:the|an?|le|la|les|l|un|une) (?=.)")
/** Reliés, mais sans fiche. */
private const val UNREAD = """w.status = 'MATCHED' AND w.tmdb_id IS NOT NULL AND w.present = 1
  AND NOT EXISTS (SELECT 1 FROM titles t WHERE t.type = w.type AND t.tmdb_id = w.tmdb_id)"""
private const val WORK = "w.id, w.type, w.name, w.year, w.provider_id"
private const val LACKING = "$WORK, w.status, w.tmdb_id, EXISTS (SELECT 1 FROM titles t WHERE t.type = w.type AND t.tmdb_id = w.tmdb_id) AS known"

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
}

/** Par note : les titres peu notés à la fin, dans le même ordre que les pages de TMDB. */
private fun ranked(sort: Sort): String = if (sort == Sort.RATING) "votes < $RATED, rating IS NULL, rating DESC, tmdb_id" else order(sort)

private fun like(search: String): String = normalize(search).let { if (it.isEmpty()) "%" else "%${it.replace(' ', '%')}%" }

/** Critères des rangées de suggestions. Un critère absent ne filtre rien. */
data class Pick(
    val type: MediaType = MediaType.MOVIE, val genres: List<Int> = emptyList(), val not: List<Int> = emptyList(),
    val from: String? = null, val to: String? = null, val minRating: Double? = null, val minVotes: Int? = null, val maxVotes: Int? = null,
    val sort: Sort = Sort.POPULARITY, val limit: Int = 80
)

data class Opinions(val listed: List<Title>, val liked: List<Title>, val disliked: Set<String>)
/** Ce qu'il faut demander à TMDB pour afficher des titres. */
class Lacking(val titles: List<Pair<MediaType, Int>> = emptyList(), val works: List<Work> = emptyList()) {
    val isEmpty: Boolean get() = titles.isEmpty() && works.isEmpty()
}
/** Fiche lue seule ; `record` null : TMDB ne connaît pas cet identifiant. */
class Reading(val type: MediaType, val id: Int, val record: TitleRecord?)

/** Un titre normalisé, avec et sans article : « Conjuring » pour « The Conjuring ». */
private fun namesFor(titles: List<String>): List<String> = titles.map(::normalize).filter { it.isNotEmpty() }.flatMap { name ->
    val bare = LEADING.replaceFirst(name, "")
    listOf(name, bare) + ARTICLES.map { "$it $bare" }
}.distinct()
/** Rien à échapper : un nom normalisé n'a que des lettres, des chiffres et des espaces. */
private fun jsonOf(texts: List<String>): String = texts.joinToString(",", "[", "]") { "\"$it\"" }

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
    fun work(): Work = Work(long("id"), type(), text("name"), int("year").takeIf { it > 0 }, if (has("provider_id")) int("provider_id") else null)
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
        db.execSQL("PRAGMA cache_size = -8000")
        val version = one("PRAGMA user_version") { it.long("user_version") }!!
        if (version < VERSION) transaction {
            if (version == 0L) script(SCHEMA)
            else {
                if (version == 1L) db.execSQL("ALTER TABLE works ADD COLUMN clue TEXT")
                if (version < 3) splitWorks()
                // Les logos des sagas ; la liste livrée avec cette version les remplit.
                else if (version == 3L) db.execSQL("ALTER TABLE sagas ADD COLUMN logo TEXT")
                // Version 5 : une version choisie à la main se distingue d'une version prise d'office.
                db.execSQL("ALTER TABLE progress ADD COLUMN picked INTEGER NOT NULL DEFAULT 0")
            }
            db.execSQL("PRAGMA user_version = $VERSION")
        }
        // Après la mise à niveau : reconstruire une table dont d'autres dépendent demande de suspendre la vérification des liens.
        db.execSQL("PRAGMA foreign_keys = ON")
    }

    private fun script(text: String) = text.split(";\n").map { it.trim().removeSuffix(";") }.filter { it.isNotEmpty() }.forEach(db::execSQL)

    /** Version 3 : un même nom peut désigner deux œuvres, et chaque élément retient sa langue. */
    private fun splitWorks() {
        val columns = "id, type, name, year, provider_id, status, manual, score, tmdb_id, search, added, present, recent"
        script(
            """
            ALTER TABLE works RENAME TO works_before;
            DROP INDEX IF EXISTS works_tmdb;
            DROP INDEX IF EXISTS works_state;
            DROP INDEX IF EXISTS works_clue;
            CREATE TABLE works $WORKS;
            INSERT INTO works ($columns) SELECT $columns FROM works_before;
            CREATE TABLE items_after $ITEMS;
            INSERT INTO items_after (source_id, type, ref, work_id) SELECT source_id, type, ref, work_id FROM items;
            DROP TABLE items;
            ALTER TABLE items_after RENAME TO items;
            DROP TABLE works_before;
            ALTER TABLE sources ADD COLUMN reading INTEGER NOT NULL DEFAULT 0;
            UPDATE works SET status = 'PENDING', score = NULL, tmdb_id = NULL WHERE manual = 0 AND status IN ('REVIEW', 'NONE');
            $SINCE_3"""
        )
    }

    fun close() {
        prepared.values.forEach { it.close() }
        db.close()
    }

    /** Requêtes qui reviennent pour chaque titre d'une page : les préparer une fois compte, sur une télé. */
    private val prepared = HashMap<String, SQLiteStatement>()
    private fun ready(sql: String, args: Array<out Any?>): SQLiteStatement =
        prepared.getOrPut(sql) { db.prepare(sql) }.also { it.reset(); it.clearBindings(); it.bind(args) }
    private fun <T> often(sql: String, vararg args: Any?, read: (Record) -> T): List<T> {
        val statement = ready(sql, args)
        val record = Record(statement)
        return buildList { while (statement.step()) add(read(record)) }.also { statement.reset() }
    }
    private fun repeated(sql: String, vararg args: Any?) = ready(sql, args).run { step(); reset() }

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
        linkKnown()
        db.execSQL("DELETE FROM titles WHERE NOT EXISTS (SELECT 1 FROM works w WHERE w.type = titles.type AND w.tmdb_id = titles.tmdb_id)")
        db.execSQL("UPDATE titles SET owned = $OWNED")
    }

    /** Le fournisseur donne l'identifiant TMDB : le titre est à vous tout de suite, sans rien demander. */
    private fun linkKnown() {
        db.execSQL("UPDATE works SET status = 'MATCHED', tmdb_id = provider_id WHERE status = 'PENDING' AND manual = 0 AND score IS NULL AND provider_id IS NOT NULL")
        groups = null
    }

    /** Une base d'avant la version 3 n'a pas encore été reliée ainsi. */
    fun link() = transaction {
        if (count("works WHERE status = 'PENDING' AND manual = 0 AND score IS NULL AND provider_id IS NOT NULL") > 0) {
            linkKnown()
            db.execSQL("UPDATE titles SET owned = $OWNED")
            outdateFeeds(true)
        }
    }

    /** Vrai si les titres ont assez changé pour recomposer les pages. */
    fun saveImport(id: Long?, name: String, sealed: ByteArray, items: List<ImportedItem>, now: Long = System.currentTimeMillis()): Boolean = transaction {
        val source = if (id == null) {
            one("INSERT INTO sources (name, sealed, imported_at, reading) VALUES (?, ?, ?, $READING) RETURNING id", name, sealed, now) { it.long("id") }!!
        } else {
            // Le foyer peut avoir changé le mot de passe.
            run("UPDATE sources SET imported_at = ?, sealed = ?, reading = $READING WHERE id = ?", now, sealed, id)
            run("DELETE FROM items WHERE source_id = ?", id)
            id
        }
        class Known(val id: Long, val provider: Int?, val manual: Boolean)
        var fresh = 0
        for (item in items) {
            // L'année 0 représente « inconnue ».
            val year = item.year ?: 0
            val same = often("SELECT id, provider_id, manual FROM works WHERE type = ? AND name = ? AND year = ? ORDER BY id", item.type, item.name, year) {
                Known(it.long("id"), if (it.has("provider_id")) it.int("provider_id") else null, it.flag("manual"))
            }
            // Une correction faite à la main vaut pour ce nom, quel que soit l'identifiant annoncé.
            val found = same.firstOrNull { it.manual } ?: same.firstOrNull { it.provider == item.providerId }
                ?: if (item.providerId == null) same.singleOrNull() else same.firstOrNull { it.provider == null }
            val work = found?.id ?: often(
                "INSERT INTO works (type, name, year, provider_id, search, added, recent) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                item.type, item.name, year, item.providerId, normalize(item.name), item.added ?: now,
                maxOf(year, BRACKET_YEAR.find(item.name)?.groupValues?.get(1)?.toInt() ?: 0)
            ) { it.long("id") }.single().also { fresh++ }
            // Un identifiant arrive pour un nom resté sans réponse : on repart de lui.
            if (found != null && found.provider == null && item.providerId != null) repeated(
                "UPDATE works SET provider_id = ?, score = CASE WHEN status = 'MATCHED' THEN score END, status = CASE WHEN status = 'MATCHED' THEN status ELSE 'PENDING' END WHERE id = ? AND manual = 0",
                item.providerId, work
            )
            repeated("INSERT OR REPLACE INTO items (source_id, type, ref, work_id, language, category) VALUES (?, ?, ?, ?, ?, ?)", source, item.type, item.ref, work, item.language, item.category)
        }
        settle()
        (id == null || fresh > items.size * RENEWAL).also(::outdateFeeds)
    }

    /** Change quand les titres possédés ne sont plus les mêmes. */
    var generation = 0
        private set
    /** Noms croisés dans une page, que seule une recherche peut trancher. */
    val doubts = LinkedHashSet<Long>()
    /** Noms reliés à un titre depuis l'ouverture : dit si une recherche a trouvé quelque chose. */
    var linked = 0
        private set

    /** Après un gros changement, les listes sont à relire depuis le début ; sinon, un simple coup d'œil suffira. */
    fun outdateFeeds(entirely: Boolean) {
        generation++
        db.execSQL(if (entirely) "DELETE FROM feeds" else "UPDATE feeds SET at = 0")
    }

    fun feed(key: String): FeedState = one("SELECT page, found, barren, done, at FROM feeds WHERE key = ?", key) {
        FeedState(it.int("page"), it.int("found"), it.int("barren"), it.flag("done"), it.long("at"))
    } ?: FeedState()

    fun saveFeed(key: String, s: FeedState) =
        run("INSERT OR REPLACE INTO feeds (key, page, found, barren, done, at) VALUES (?, ?, ?, ?, ?, ?)", key, s.page, s.found, s.barren, s.done, s.at)

    /** Les listes liées à une date ne resservent plus. */
    fun forgetFeeds(before: Long) = run("DELETE FROM feeds WHERE at < ? AND key LIKE '%?%'", before)

    private fun ownedNow(type: MediaType, id: Int) = repeated("UPDATE titles SET owned = $OWNED WHERE type = ? AND tmdb_id = ?", type, id)

    /**
     * Parmi des titres venus de TMDB, ceux que vous avez : par identifiant, sinon par nom et année.
     * Leur fiche est retenue au passage, et comparée au nom donné par la source.
     */
    fun recognize(records: List<TitleRecord>): Set<String> = transaction {
        val keys = LinkedHashSet<String>()
        for (record in records.distinctBy { it.title.key }) {
            val (id, type) = record.title
            val year = record.title.year
            val names = namesFor(listOf(record.title.title, record.originalTitle))
            val unsure = mutableListOf<Long>()
            often(
                "SELECT id, clue FROM works INDEXED BY works_clue WHERE type = ? AND clue IN (SELECT value FROM json_each(?)) AND status = 'PENDING' AND manual = 0",
                type, jsonOf(names.flatMap { listOf("$it|$year", "$it|") })
            ) { it.long("id") to it.text("clue") }.forEach { (work, clue) ->
                if (year.isNotEmpty() && clue.endsWith("|$year") && record.votes >= KNOWN_VOTES) {
                    repeated("UPDATE works SET status = 'MATCHED', tmdb_id = ?, score = 1 WHERE id = ?", id, work)
                    groups = null
                    linked++
                } else unsure += work
            }
            fun mine(): Boolean = often("SELECT 1 FROM works WHERE type = ? AND tmdb_id = ? AND status = 'MATCHED' AND present = 1 LIMIT 1", type, id) { true }.isNotEmpty()
            if (!mine()) {
                // Déjà à vous sous un autre nom ? L'ouverture de sa fiche retrouvera ceux-ci. Sinon, TMDB tranchera.
                doubts += unsure
                continue
            }
            saveTitle(record)
            check(type, id)
            ownedNow(type, id)
            if (mine()) keys += record.title.key
        }
        keys
    }

    /** Noms encore sans fiche qui correspondent à l'un des titres connus d'un film : ceux que l'année confirme, puis les autres. */
    fun namesakes(type: MediaType, titles: List<String>, year: String): Pair<List<Long>, List<Work>> {
        val rows = all(
            "SELECT $WORK, w.clue, w.status FROM works w WHERE w.type = ? AND w.clue IN (SELECT value FROM json_each(?)) AND w.status <> 'MATCHED' AND w.manual = 0",
            type, jsonOf(namesFor(titles).flatMap { listOf("$it|$year", "$it|") })
        ) { Triple(it.work(), it.text("clue"), it.text("status")) }
        val (sure, others) = rows.partition { (_, clue) -> year.isNotEmpty() && clue.endsWith("|$year") }
        return sure.map { it.first.id } to others.filter { it.third == MatchStatus.PENDING.name }.map { it.first }
    }

    fun linkTo(works: List<Long>, type: MediaType, id: Int) = transaction {
        for (work in works) run("UPDATE works SET status = 'MATCHED', tmdb_id = ?, score = 1 WHERE id = ? AND manual = 0", id, work)
        ownedNow(type, id)
        groups = null
        linked += works.size
    }

    /** Le dernier nom arrivé sans identifiant et encore inconnu, ou 0. */
    fun nameless(): Int = one("SELECT COALESCE(MAX(id), 0) AS last FROM works WHERE status = 'PENDING' AND manual = 0 AND provider_id IS NULL AND present = 1") { it.int("last") }!!

    /** Relie sans rien demander les noms datés qui sont ceux d'un film de saga connu. */
    fun linkFilms(films: List<SagaFilm>) = transaction {
        for ((id, year, names) in films) {
            val found = often(
                "SELECT id FROM works INDEXED BY works_clue WHERE type = 'movie' AND clue IN (SELECT value FROM json_each(?)) AND status = 'PENDING' AND manual = 0 AND provider_id IS NULL",
                jsonOf(namesFor(names).map { "$it|$year" })
            ) { it.long("id") }
            if (found.isEmpty()) continue
            for (work in found) repeated("UPDATE works SET status = 'MATCHED', tmdb_id = ?, score = 1 WHERE id = ?", id, work)
            ownedNow(MediaType.MOVIE, id)
            groups = null
            linked += found.size
        }
    }

    fun works(ids: Collection<Long>): List<Work> = all("SELECT $WORK FROM works w WHERE w.id IN (SELECT value FROM json_each(?)) AND w.status = 'PENDING'", ids.joinToString(",", "[", "]")) { it.work() }

    private fun lacking(sql: String, vararg args: Any?): Lacking {
        val rows = all(sql, *args) { Triple(it.work(), it.text("status"), if (it.flag("known") || !it.has("tmdb_id")) null else it.int("tmdb_id")) }
        return Lacking(
            rows.filter { it.second == MatchStatus.MATCHED.name }.mapNotNull { (work, _, id) -> id?.let { work.type to it } }.distinct(),
            rows.filter { it.second == MatchStatus.PENDING.name }.map { it.first }
        )
    }

    /** Titres reliés dont la fiche n'est pas encore là. */
    fun unread(limit: Int): List<Pair<MediaType, Int>> =
        all("SELECT DISTINCT w.type, w.tmdb_id FROM works w WHERE $UNREAD ORDER BY w.added DESC LIMIT ?", limit) { it.type() to it.int("tmdb_id") }

    /** Ceux que vous avez commencés ou notés : leur fiche doit revenir avec la source. */
    fun cherished(): List<Pair<MediaType, Int>> = all(
        "SELECT DISTINCT w.type, w.tmdb_id FROM works w WHERE (w.type, w.tmdb_id) IN (SELECT type, tmdb_id FROM opinions UNION SELECT type, tmdb_id FROM progress) AND $UNREAD"
    ) { it.type() to it.int("tmdb_id") }

    /** Dans les derniers ajouts, ce qui n'a pas encore de fiche. */
    fun arrivals(limit: Int): Lacking = lacking(
        """SELECT $LACKING FROM works w WHERE w.status IN ('MATCHED', 'PENDING') AND w.present = 1
             AND w.added > (SELECT MIN(added) + $DAY FROM works) ORDER BY w.added DESC LIMIT ?""", limit
    )

    /** Noms de vos sources qui répondent à une recherche, et dont la fiche manque. */
    fun sought(search: String, limit: Int): Lacking = lacking(
        "SELECT $LACKING FROM works w WHERE w.search LIKE ? AND w.present = 1 AND (w.status = 'PENDING' OR ($UNREAD)) ORDER BY length(w.search) LIMIT ?", like(search), limit
    )

    /** La fiche est là : le nom du fournisseur lui ressemble-t-il ? Sinon, le titre repart en recherche complète. */
    private fun check(type: MediaType, id: Int) {
        val works = often("SELECT id, name FROM works WHERE type = ? AND tmdb_id = ? AND status = 'MATCHED' AND score IS NULL", type, id) { it.long("id") to it.text("name") }
        if (works.isEmpty()) return
        val (title, search) = often("SELECT title, search FROM titles WHERE type = ? AND tmdb_id = ?", type, id) { it.text("title") to it.text("search") }.single()
        val titles = listOf(title, search.drop(normalize(title).length + 1)).filter { it.isNotEmpty() }
        for ((work, name) in works) {
            if (isClose(name, titles)) repeated("UPDATE works SET score = 1 WHERE id = ?", work)
            else {
                repeated("UPDATE works SET status = 'PENDING', score = 0, tmdb_id = NULL WHERE id = ?", work)
                doubts += work
                groups = null
            }
        }
    }

    /** Compare les noms tout juste reliés aux fiches déjà connues. Faux quand il n'en reste plus. */
    fun checkKnown(limit: Int): Boolean = transaction {
        val rows = all(
            """SELECT DISTINCT t.type, t.tmdb_id FROM titles t JOIN works w ON w.type = t.type AND w.tmdb_id = t.tmdb_id
               WHERE w.status = 'MATCHED' AND w.score IS NULL AND w.manual = 0 LIMIT ?""", limit
        ) { it.type() to it.int("tmdb_id") }
        for ((type, id) in rows) {
            check(type, id)
            ownedNow(type, id)
        }
        rows.isNotEmpty()
    }

    fun saveReads(list: List<Reading>) = transaction {
        for (r in list) {
            if (r.record != null) {
                saveTitle(r.record)
                check(r.type, r.id)
                ownedNow(r.type, r.id)
            } else run("UPDATE works SET status = 'PENDING', score = 0, tmdb_id = NULL WHERE type = ? AND tmdb_id = ? AND status = 'MATCHED' AND manual = 0", r.type, r.id)
        }
        groups = null
    }

    /** Sagas livrées avec l'app, écrites une fois par version. `lines` : numéro, nom, image, popularité, films et logo, séparés par des tabulations. */
    fun loadSagas(edition: String, lines: () -> Sequence<String>) {
        if (one("SELECT edition FROM saga_edition") { it.text("edition") } == edition) return
        transaction {
            for (table in listOf("sagas", "saga_films", "saga_edition")) db.execSQL("DELETE FROM $table")
            for (line in lines()) {
                val fields = line.split('\t')
                val (id, name, backdrop, popularity, films) = fields
                repeated("INSERT INTO sagas (id, name, backdrop, popularity, logo) VALUES (?, ?, ?, ?, ?)", id.toInt(), name, backdrop.ifEmpty { null }, popularity.toDouble(), fields.getOrNull(5)?.ifEmpty { null })
                for (film in films.split(',')) repeated("INSERT OR REPLACE INTO saga_films (film_id, saga_id) VALUES (?, ?)", film.toInt(), id.toInt())
            }
            run("INSERT INTO saga_edition (edition) VALUES (?)", edition)
        }
        groups = null
    }

    fun removeSource(id: Long) = transaction {
        run("DELETE FROM sources WHERE id = ?", id)
        settle()
        outdateFeeds(true)
    }

    /** Les fiches encore utiles à une correction faite à la main restent, comme les avis et les reprises. */
    fun eraseSources() {
        transaction {
            db.execSQL("DELETE FROM items")
            db.execSQL("DELETE FROM sources")
            settle()
            outdateFeeds(true)
        }
        // Sans cela, les identifiants effacés resteraient dans le fichier, qui garderait sa taille.
        db.execSQL("VACUUM")
        one("PRAGMA wal_checkpoint(TRUNCATE)") {}
    }

    fun sealedSources(): List<Pair<Long, ByteArray>> = all("SELECT id, sealed FROM sources ORDER BY id") { it.long("id") to it.blob("sealed") }

    /** Films et séries différents, reconnus ou non, dans ces sources ou dans toutes. */
    fun size(sources: Collection<Long>? = null): TitleCount {
        val title = "COALESCE(CAST(tmdb_id AS TEXT), clue, 'n' || id)"
        val from = if (sources == null) "present = 1" else "id IN (SELECT work_id FROM items WHERE source_id IN (${sources.joinToString()}))"
        val rows = all("SELECT type, COUNT(DISTINCT $title) AS n FROM works WHERE $from GROUP BY type") { it.type() to it.int("n") }.toMap()
        return TitleCount(rows[MediaType.MOVIE] ?: 0, rows[MediaType.TV] ?: 0)
    }

    fun sealedSource(id: Long): Pair<String, ByteArray>? = one("SELECT name, sealed FROM sources WHERE id = ?", id) { it.text("name") to it.blob("sealed") }

    fun sources(): List<SourceInfo> = all(
        """SELECT s.id, s.name, s.imported_at, s.reading < $READING AS outdated,
             (SELECT COUNT(*) FROM items WHERE source_id = s.id AND type = 'movie') AS movies,
             (SELECT COUNT(*) FROM items WHERE source_id = s.id AND type = 'tv') AS series
           FROM sources s ORDER BY s.id"""
    ) { SourceInfo(it.long("id"), it.text("name"), it.long("imported_at"), it.int("movies"), it.int("series"), it.flag("outdated")) }

    /** Relié mais sans fiche : le titre est à vous, mais pas encore dans les pages. */
    fun counts(): Map<MatchStatus, Int> {
        val rows = all("SELECT status, COUNT(*) AS n FROM works WHERE present = 1 GROUP BY status") { MatchStatus.valueOf(it.text("status")) to it.int("n") }.toMap()
        val unread = count("works w WHERE $UNREAD")
        return rows + mapOf(MatchStatus.MATCHED to (rows[MatchStatus.MATCHED] ?: 0) - unread, MatchStatus.PENDING to (rows[MatchStatus.PENDING] ?: 0) + unread)
    }

    /** Les plus récents d'abord, films et séries en alternance : les deux rubriques se remplissent ensemble. */
    fun pending(limit: Int): List<Work> {
        val (films, series) = MediaType.entries.map { pending(it, limit) }
        return (0 until limit).flatMap { listOfNotNull(films.getOrNull(it), series.getOrNull(it)) }.take(limit)
    }

    private fun pending(type: MediaType, limit: Int): List<Work> = all(
        "SELECT $WORK FROM works w WHERE w.status = 'PENDING' AND w.present = 1 AND w.type = ? ORDER BY w.recent DESC, w.id LIMIT ?", type, limit
    ) { it.work() }

    /** Identifiants douteux restés sans réponse. */
    fun doubted(limit: Int): List<Work> =
        all("SELECT $WORK FROM works w WHERE w.status = 'PENDING' AND w.present = 1 AND w.provider_id IS NOT NULL LIMIT ?", limit) { it.work() }

    /** Noms dont l'indice reste à calculer. `status` : ceux à reconnaître pressent, les autres servent plus tard. */
    fun withoutClue(status: MatchStatus, limit: Int): List<Work> =
        all("SELECT $WORK FROM works w WHERE w.status = ? AND w.present = 1 AND w.clue IS NULL LIMIT ?", status, limit) { it.work() }

    fun saveClues(clues: List<Pair<Long, String>>) = transaction { for ((id, clue) in clues) run("UPDATE works SET clue = ? WHERE id = ?", clue, id) }

    /**
     * Reprend la fiche trouvée pour le même titre écrit autrement, souvent dans une autre source, sans la redemander à TMDB.
     * Rend ce qui reste à chercher. Au moindre doute (homonymes, correction à la main, identifiant contraire), on cherche.
     */
    fun adoptTwins(works: List<Work>): List<Work> = transaction {
        works.filter { work ->
            val twins = all(
                """SELECT t.tmdb_id AS id, MAX(t.score) AS score FROM works w JOIN works t ON t.type = w.type AND t.clue = w.clue
                   WHERE w.id = ? AND w.clue <> '' AND t.id <> w.id AND t.status = 'MATCHED' AND t.manual = 0 AND t.score IS NOT NULL
                     AND (w.provider_id IS NULL OR w.provider_id = t.tmdb_id) AND (t.provider_id IS NULL OR w.clue NOT LIKE '%|')
                   GROUP BY t.tmdb_id LIMIT 2""", work.id
            ) { it.int("id") to it.double("score") }
            val (id, score) = twins.singleOrNull() ?: return@filter true
            run("UPDATE works SET status = 'MATCHED', score = ?, tmdb_id = ? WHERE id = ? AND manual = 0", score, id, work.id)
            ownedNow(work.type, id)
            groups = null
            linked++
            false
        }
    }

    private fun saveTitle(record: TitleRecord) {
        val t = record.title
        repeated(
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
        if (record.genres.isNotEmpty()) repeated("DELETE FROM title_genres WHERE type = ? AND tmdb_id = ?", t.type, t.id)
        for (genre in record.genres) repeated("INSERT OR IGNORE INTO title_genres (type, genre_id, tmdb_id) VALUES (?, ?, ?)", t.type, genre, t.id)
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
            for (id in setOfNotNull(before.second, result.title?.title?.id)) ownedNow(before.first, id)
            if (result.status == MatchStatus.MATCHED) linked++
        }
        groups = null
    }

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
            all("SELECT * FROM $from ORDER BY ${ranked(q.sort)} LIMIT ? OFFSET ?", *args.toTypedArray(), q.limit, q.offset) { it.title() }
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

    /** Tous les univers, gardés tant que les titres possédés ne changent pas. */
    private var groups: List<Group>? = null
    private fun groups(): List<Group> = groups ?: run {
        val picked = FRANCHISES.flatMap { it.titles }.joinToString(",") { key -> splitKey(key).let { (type, id) -> "('${type.id}',$id)" } }
        // La plupart des titres n'appartiennent à aucun univers : inutile de les lire. La fiche, elle, peut manquer encore.
        val members = all(
            """SELECT w.type, w.tmdb_id, COALESCE(s.id, t.collection_id) AS collection_id, COALESCE(s.name, t.collection_name) AS collection_name,
                 COALESCE(t.popularity, s.popularity, 0) AS popularity, COALESCE(t.backdrop, '$SAGA_IMAGES' || s.backdrop) AS backdrop
               FROM works w LEFT JOIN titles t ON t.type = w.type AND t.tmdb_id = w.tmdb_id
                 LEFT JOIN saga_films f ON w.type = 'movie' AND f.film_id = w.tmdb_id LEFT JOIN sagas s ON s.id = f.saga_id
               WHERE w.status = 'MATCHED' AND w.present = 1 AND w.tmdb_id IS NOT NULL
                 AND (s.id IS NOT NULL OR t.collection_id IS NOT NULL OR (w.type, w.tmdb_id) IN (VALUES $picked)) GROUP BY w.type, w.tmdb_id"""
        ) {
            Member("${it.text("type")}-${it.int("tmdb_id")}", if (it.has("collection_id")) it.int("collection_id") else null, it.textOrNull("collection_name"), it.double("popularity"), it.textOrNull("backdrop"))
        }
        val sagas = all("SELECT s.id, s.popularity, s.logo, COUNT(*) AS n FROM saga_films f JOIN sagas s ON s.id = f.saga_id GROUP BY s.id") { it.int("id") to Saga(it.double("popularity"), it.int("n"), it.textOrNull("logo")?.let { path -> LOGO_IMAGES + path }) }.toMap()
        buildUniverses(members, FRANCHISES, sagas)
    }.also { groups = it }

    /** Où en sont les titres commencés. Une série est vue quand tous ses épisodes connus le sont. */
    private fun states(): Map<String, Seen> = all(
        """SELECT p.type, p.tmdb_id, SUM(p.done) AS done,
             CASE p.type WHEN 'tv' THEN (SELECT COUNT(*) FROM episodes e WHERE e.tmdb_id = p.tmdb_id) ELSE 1 END AS total
           FROM progress p GROUP BY p.type, p.tmdb_id"""
    ) { "${it.text("type")}-${it.int("tmdb_id")}" to if (it.int("total") > 0 && it.int("done") >= it.int("total")) Seen.SEEN else Seen.STARTED }.toMap()

    private fun card(g: Group, states: Map<String, Seen>, backdrop: String?): UniverseCard =
        UniverseCard(g.key, g.name, g.kind, g.members.size, backdrop, g.collections, g.franchise?.look, g.logo, g.members.count { states[it.key] == Seen.SEEN })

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
        val layout = layoutOf(STORIES[found.franchise?.id], items, saga = found.name)
        val ordered = if (layout is UniverseLayout.Chapters) layout.chapters.map { it.title } + items else items
        val unseen = ordered.firstOrNull { states[it.key] != Seen.SEEN }
        return Universe(
            card(found, states, pickBackdrops(all)[key]), found.franchise?.id, states.filterKeys { it in keys },
            resumeList(Int.MAX_VALUE).firstOrNull { it.title.key in keys } ?: unseen?.let { ContinueItem(it, 0, 0) }, layout, items
        )
    }

    /** Titres d'un univers dont la fiche manque, les sagas qui les donneraient d'un coup, et ses titres choisis. */
    fun missingFrom(key: String): Triple<List<Int>, List<Pair<MediaType, Int>>, List<String>> {
        val group = groups().firstOrNull { it.key == key } ?: return Triple(emptyList(), emptyList(), emptyList())
        val unread = group.members.map { splitKey(it.key) }.filter { (type, id) -> count("titles WHERE type = ? AND tmdb_id = ?", type, id) == 0 }
        return Triple(group.collections, unread, group.franchise?.titles.orEmpty())
    }

    fun titleOf(key: String): Title? = splitKey(key).let { (type, id) -> one("SELECT * FROM titles WHERE type = ? AND tmdb_id = ?", type, id) { it.title() } }

    fun universesOf(key: String): List<UniverseCard> {
        val states = states()
        return groups().filter { g -> g.members.any { it.key == key } }.map { card(it, states, null) }
    }

    /** `shown` : seulement ceux dont la fiche est là, donc déjà dans les pages. */
    fun ownedAmong(keys: Collection<String>, shown: Boolean = false): Set<String> {
        if (keys.isEmpty()) return emptySet()
        val values = keys.joinToString(",") { key -> splitKey(key).let { (type, id) -> "('${type.id}',$id)" } }
        return all("SELECT DISTINCT type, tmdb_id FROM ${if (shown) "owned WHERE" else "works WHERE status = 'MATCHED' AND present = 1 AND"} (type, tmdb_id) IN (VALUES $values)") { "${it.text("type")}-${it.int("tmdb_id")}" }.toSet()
    }

    /** Une ligne par nom, source et langue. Sans langue connue, la catégorie les distingue : rien n'est caché en silence. */
    fun versions(type: MediaType, id: Int): List<Version> = all(
        """SELECT w.id AS work_id, w.name, s.name AS source, s.id || '/' || MIN(i.ref) AS key, i.language, MIN(i.category) AS category
           FROM works w JOIN items i ON i.work_id = w.id JOIN sources s ON s.id = i.source_id
           WHERE w.type = ? AND w.tmdb_id = ? AND w.status = 'MATCHED'
           GROUP BY w.id, s.id, i.language, CASE WHEN i.language IS NULL THEN i.category END ORDER BY w.name, s.id""", type, id
    ) {
        // Une source pas encore relue depuis la mise à jour n'a pas de langue : le nom suffit souvent.
        Version(it.text("key"), it.long("work_id"), it.text("name"), it.text("source"), it.textOrNull("language") ?: languageOfName(it.text("name")), it.textOrNull("category"))
    }.sortedBy { v -> LANGUAGE_ORDER.indexOf(v.language).let { if (it < 0) LANGUAGE_ORDER.size else it } }

    /** Version lue en dernier, si elle existe encore ; vrai si on l'avait choisie à la main. */
    fun lastVersion(type: MediaType, id: Int): Pair<String, Boolean>? =
        one("SELECT version, picked FROM progress WHERE type = ? AND tmdb_id = ? ORDER BY at DESC LIMIT 1", type, id) { it.text("version") to it.flag("picked") }
            ?.takeIf { (last) -> versions(type, id).any { it.key == last } }

    fun progressOf(type: MediaType, id: Int): List<EpisodeProgress> =
        all("SELECT * FROM progress WHERE type = ? AND tmdb_id = ? ORDER BY at DESC", type, id) {
            EpisodeProgress(it.int("season"), it.int("episode"), Progress(it.double("position"), it.double("duration"), it.flag("done")), it.long("at"))
        }

    fun saveProgress(target: PlayTarget, version: String, position: Double, duration: Double, picked: Boolean = false) {
        if (duration <= 0 || position < MIN_POSITION) return
        val done = position / duration >= WATCHED
        run(
            "INSERT OR REPLACE INTO progress (type, tmdb_id, season, episode, position, duration, done, version, picked, at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            target.type, target.id, target.season, target.episode, if (done) 0.0 else position, duration, done, version, picked, System.currentTimeMillis()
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
        val LANGUAGE_ORDER = listOf("fr", "multi", null, "vost", "vo", "en")
        const val SAGA_IMAGES = "https://image.tmdb.org/t/p/w1280"
private const val LOGO_IMAGES = "https://image.tmdb.org/t/p/w500"
        const val OWNED = "EXISTS (SELECT 1 FROM works w WHERE w.type = titles.type AND w.tmdb_id = titles.tmdb_id AND w.status = 'MATCHED' AND w.present = 1)"
    }
}
