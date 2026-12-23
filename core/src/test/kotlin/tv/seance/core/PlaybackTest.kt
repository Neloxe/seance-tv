package tv.seance.core

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.*

class PlaybackTest {
    private fun v(key: String, name: String) = Version(key, 1, name, "s")
    private fun c(id: Int, rank: Int = 0) = Choice("$id/x", rank)

    @Test fun `ne propose jamais une autre langue annoncée, et garde la qualité la plus proche`() {
        val versions = listOf(v("1/a", "FR | Dune (2021) 1080p"), v("2/b", "Dune (2021) VOSTFR"), v("3/c", "EN | Dune (2021)"), v("4/d", "Dune 4K MULTI"), v("5/e", "Dune (2021)"), v("6/f", "Dune VFF 1080p"))
        assertEquals(listOf(1L, 6, 4, 5), candidatesFor(versions, "1/a").map { it.source })
        assertEquals(listOf("9/z"), candidatesFor(versions, "9/z").map { it.version })
    }

    private fun run(list: List<Choice>, rooms: Map<Int, Room> = emptyMap(), broken: Map<Int, Failure> = emptyMap()): Pair<String, String> = runBlocking {
        val tried = mutableListOf<String>()
        val result = try {
            firstWorking(list, { rooms[it.source.toInt()] ?: Room(0) }) { choice, last ->
                tried += "${choice.source}${if (last) "!" else ""}"
                broken[choice.source.toInt()]?.let { throw SeanceError(it) }
                "ok"
            }
        } catch (error: SeanceError) { error.failure.name }
        result to tried.joinToString(" ")
    }

    @Test fun `essaie les sources l'une après l'autre`() {
        val full = Room(0, SeanceError(Failure.STREAM_LIMIT))
        assertEquals("ok" to "1", run(listOf(c(1), c(2))))
        assertEquals("ok" to "1 3", run(listOf(c(1), c(2), c(3), c(4, 1)), mapOf(2 to Room(1), 3 to Room(4), 4 to Room(9)), mapOf(1 to Failure.STREAM_REFUSED)))
        assertEquals("ok" to "2!", run(listOf(c(1), c(2)), mapOf(1 to full)))
        assertEquals("STREAM_LIMIT" to "", run(listOf(c(1), c(2)), mapOf(1 to full, 2 to full)))
        // Un abonnement expiré n'est essayé qu'en dernier, mais il l'est.
        assertEquals("ok" to "2", run(listOf(c(1), c(2)), mapOf(1 to Room(-1))))
        assertEquals("ok" to "1!", run(listOf(c(1)), mapOf(1 to Room(-1))))
        val missing = (1..3).associateWith { Failure.STREAM_MISSING }
        assertEquals("STREAM_MISSING" to "1 2 3!", run(listOf(c(1), c(2), c(3), c(4)), broken = missing))
    }

    @Test fun `met de côté ce qui vient d'échouer, un moment`() {
        var now = 0L
        val health = Health { now }
        val list = listOf(c(1), c(2), Choice("2/y"))
        health.failed("2/x", Failure.STREAM_MISSING)
        assertEquals(listOf("1/x", "2/y", "2/x"), health.order(list).map { it.version })
        health.failed("1/x", Failure.STREAM_REFUSED)
        assertEquals(listOf("2/y", "1/x", "2/x"), health.order(list).map { it.version })
        now = 11 * 60_000
        assertEquals(list, health.order(list))
    }

    private fun account(text: String) = readAccount(json.parseToJsonElement(text) as JsonObject, now = 1_800_000_000_000)

    @Test fun `lit l'état de l'abonnement`() {
        assertEquals(Account(2, 1, 1_900_000_000_000, AccountState.ACTIVE), account("""{"auth":1,"status":"Active","max_connections":"2","active_cons":"1","exp_date":"1900000000"}"""))
        assertEquals(Account(null, null, null, AccountState.ACTIVE), account("""{"auth":1,"max_connections":"0","exp_date":null}"""))
        assertEquals(AccountState.EXPIRED, account("""{"auth":1,"exp_date":1700000000}""").state)
        assertEquals(AccountState.REFUSED, account("""{"auth":"1","status":"Banned"}""").state)
        assertEquals(LocalDate.of(2030, 5, 1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), account("""{"auth":1,"exp_date":"2030-05-01 10:00:00"}""").expires)
        val busy = Account(1, 1, null, AccountState.ACTIVE)
        assertTrue(busy.isFull(false))
        assertFalse(busy.isFull(true))
        assertEquals(Failure.STREAM_LIMIT, refusalOf(busy).failure)
        assertEquals(Failure.STREAM_REFUSED, refusalOf(null).failure)
    }

    @Test fun `refuse une liste sans fin et coupe un nom géant`() {
        val endless = object : java.io.InputStream() { override fun read() = 65 }
        assertEquals(Failure.SOURCE_TOO_BIG, assertFailsWith<SeanceError> { Capped(endless, 1000).readBytes() }.failure)
        val name = parseM3u(sequenceOf("#EXTM3U", "#EXTINF:-1,FR${"-".repeat(200_000)}x", "http://h/movie/1.mp4")).single().name
        assertEquals(300, name.length)
        assertTrue(clueOf(name, null).length <= 301)
    }

    private fun film(id: Int) = TitleRecord(Title(id, MediaType.MOVIE, "T"), complete = true)
    private fun Store.add(vararg names: Pair<String, Int?>) = saveImport(null, "s", byteArrayOf(1), names.mapIndexed { i, (name, provider) -> ImportedItem(MediaType.MOVIE, "$i", name, providerId = provider) })
    private fun Store.prepare() = pending(99).also { list -> saveClues(list.map { it.id to clueOf(it.name, it.year) }) }.associateBy { it.name }
    private fun Store.match(work: Work, id: Int, manual: Boolean = false) = saveMatches(listOf(work.id to MatchResult(MatchStatus.MATCHED, 1.0, film(id))), manual)

    @Test fun `reprend une fiche déjà trouvée ailleurs, sauf au moindre doute`() {
        val clue = clueOf("Dune (2021)", null)
        for (name in listOf("FR | Dune (2021) 4K", "Dune (2021) MULTI", "DUNE 2021 VFF 1080p")) assertEquals(clue, clueOf(name, null))
        assertEquals(clue, clueOf("Dune", 2021))
        assertNotEquals(clue, clueOf("Dune (1984)", null))
        val store = Store(":memory:")
        store.add("Dune (2021)" to null, "Oslo (2020)" to 1, "Oslo (2020) FR" to 2, "Rome (2020)" to null, "Pise" to 3)
        val works = store.prepare()
        for ((name, id) in listOf("Dune (2021)" to 7, "Oslo (2020)" to 1, "Oslo (2020) FR" to 2, "Pise" to 3)) store.match(works[name]!!, id)
        store.match(works["Rome (2020)"]!!, 4, manual = true)
        store.add("FR | Dune (2021) 4K" to null, "Dune (1984) FR" to null, "Dune (2021) MULTI" to 8, "Oslo (2020) 4K" to null, "Rome (2020) 4K" to null, "Pise FR" to null)
        val left = store.adoptTwins(store.prepare().values.toList()).map { it.name }.toSet()
        assertEquals(setOf("Dune (1984) FR", "Dune (2021) MULTI", "Oslo (2020) 4K", "Rome (2020) 4K", "Pise FR"), left)
        assertEquals(2, store.versions(MediaType.MOVIE, 7).size)
    }

    @Test fun `met à niveau une bibliothèque existante, puis l'efface sans perdre les avis`() {
        val file = File.createTempFile("seance", ".db").apply { delete() }
        Store(file.path).run {
            add("Dune (2021)" to null)
            match(prepare().values.single(), 7)
            setOpinion(MediaType.MOVIE, 7, Opinion(listed = true))
            close()
        }
        BundledSQLiteDriver().open(file.path).use { db ->
            db.execSQL("DROP INDEX works_clue")
            db.execSQL("ALTER TABLE works DROP COLUMN clue")
            db.execSQL("PRAGMA user_version = 1")
        }
        val store = Store(file.path)
        assertEquals(1, store.versions(MediaType.MOVIE, 7).size)
        val old = store.withoutClue(10)
        assertEquals(listOf("Dune (2021)"), old.map { it.name })
        store.saveClues(old.map { it.id to clueOf(it.name, it.year) })
        store.add("Dune (2021) 4K" to null)
        assertEquals(emptyList(), store.adoptTwins(store.prepare().values.toList()))
        assertEquals(listOf(1, 1), store.sourceTitles().map { it.movies })
        store.eraseSources()
        assertEquals(emptyList(), store.sources())
        assertTrue(store.opinionOf(MediaType.MOVIE, 7).listed)
        store.close()
        file.delete()
    }
}
