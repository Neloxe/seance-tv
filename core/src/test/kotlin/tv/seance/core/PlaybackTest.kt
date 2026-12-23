package tv.seance.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.*

class PlaybackTest {
    private fun v(key: String, name: String) = Version(key, 1, name, "s")
    private fun c(id: Int, rank: Int = 0) = Choice("$id/x", rank.toDouble())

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

    /** Ouvre les fichiers comme la télé : un par un, en apprenant les langues au passage. */
    private fun search(announced: List<String?>, files: Map<String, List<String?>?>, audio: AudioChoice = AudioChoice.FR): Pair<String, String> {
        val heard = HashMap<String, List<String?>>()
        val versions = announced.mapIndexed { i, language -> Version("${i + 1}/x", 1, "Dune", "s", language) }
        val health = Health()
        val wish = wishFor(audio, "en")
        val opened = mutableListOf<String>()
        while (true) {
            val rivals = health.order(rankVersions(versions, wish) { heard[it] })
            val key = rivals.first().version
            opened += key.take(1)
            val file = files[key.take(1)]?.let { presume(it, impliedBy(versions.first { v -> v.key == key }.language, wish.original)) }
            if (file == null) { health.failed(key, Failure.SOURCE_UNREACHABLE); continue }
            val settled = heard[key] != null
            heard[key] = file
            if (settled || !worthLeaving(file, wish, rivals.filter { it.version != key && !health.tired(it) }.map { heard[it.version] }, false)) return key.take(1) to opened.joinToString(" ")
        }
    }

    @Test fun `cherche la langue préférée dans les vraies pistes`() {
        // La source française est en panne, la deuxième n'a pas le français, la troisième l'a.
        assertEquals("3" to "1 2 3", search(listOf("fr", "multi", "it"), mapOf("2" to listOf("spa", "eng", "ger"), "3" to listOf("ita", "fre"))))
        // Aucune ne l'a : retour à la moins gênante, et rien de plus.
        assertEquals("2" to "1 2 3 2", search(listOf("multi", null, "it"), mapOf("1" to listOf("spa"), "2" to listOf("eng"), "3" to listOf("ita"))))
        // Sans étiquette : la source le dit parfois ; sinon, une autre qui confirme passe devant.
        assertEquals("1" to "1", search(listOf("fr", "fr"), mapOf("1" to listOf(null), "2" to listOf("fre"))))
        assertEquals("2" to "1 2", search(listOf("it", "de"), mapOf("1" to listOf("und"), "2" to listOf("fre"))))
        assertEquals("2" to "1 2", search(listOf(null, null), mapOf("1" to listOf(null), "2" to listOf("fre"))))
        assertEquals("1" to "1 2 1", search(listOf("multi", null), mapOf("1" to listOf(null, null), "2" to listOf("eng"))))
        assertEquals("La langue de cette vidéo n’est pas indiquée.", missingText(AudioChoice.FR, null))
        assertEquals("2" to "2", search(listOf("fr", "de"), mapOf("1" to listOf("fre"), "2" to listOf("ger")), AudioChoice.DE))
        assertFalse(worthLeaving(listOf("spa"), wishFor(AudioChoice.FR, "en"), listOf(null, listOf("ita")), stop = true))
        assertEquals("L’allemand n’est pas disponible pour le moment.\nLecture en anglais.", missingText(AudioChoice.DE, "eng"))
        assertEquals(listOf("fr", "fr", "de", "zh", null), listOf("fre", "fr-CA", "deu", "chi", "und").map(::codeOf))
    }

    @Test fun `signale une source qui expire bientôt ou ne répond plus`() {
        val zone = ZoneId.of("Europe/Paris")
        val now = LocalDate.of(2026, 12, 23).atTime(15, 0).atZone(zone).toInstant().toEpochMilli()
        val day = 86_400_000L
        fun see(checkup: Checkup?, age: Long = day) = noticeOf(now - age, checkup, now, zone)
        fun until(at: Long?, state: AccountState = AccountState.ACTIVE) = Checkup(Account(1, 0, at, state))
        assertEquals(listOf(null, null, null), listOf(see(until(now + 15 * day)), see(until(null)), see(null)))
        assertEquals(listOf(14, 1, 0), listOf(now + 14 * day, now + 10 * 3_600_000, now + 60_000).map { see(until(it))!!.days })
        assertEquals(listOf(Trouble.EXPIRED, Trouble.REFUSED, Trouble.DOWN, Trouble.LATE), listOf(see(until(now - day, AccountState.EXPIRED)), see(until(null, AccountState.REFUSED)), see(Checkup(null, true)), see(null, 5 * day)).map { it!!.trouble })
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

    private fun film(id: Int, title: String = "T") = TitleRecord(Title(id, MediaType.MOVIE, title), complete = true)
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
        store.match(works["Dune (2021)"]!!, 7)
        // Ceux-ci viennent avec leur identifiant : leur fiche le confirme.
        store.saveReads(listOf(1 to "Oslo", 2 to "Oslo", 3 to "Pise").map { (id, title) -> Reading(MediaType.MOVIE, id, film(id, title)) })
        store.saveClues(store.withoutClue(MatchStatus.MATCHED, 99).map { it.id to clueOf(it.name, it.year) })
        store.match(works["Rome (2020)"]!!, 4, manual = true)
        store.add("FR | Dune (2021) 4K" to null, "Dune (1984) FR" to null, "Dune (2021) MULTI" to 8, "Oslo (2020) 4K" to null, "Rome (2020) 4K" to null, "Pise FR" to null)
        val left = store.adoptTwins(store.prepare().values.toList()).map { it.name }.toSet()
        assertEquals(setOf("Dune (1984) FR", "Oslo (2020) 4K", "Rome (2020) 4K", "Pise FR"), left)
        assertEquals(2, store.versions(MediaType.MOVIE, 7).size)
    }

    @Test fun `efface la bibliothèque sans perdre les avis`() {
        val file = File.createTempFile("seance", ".db").apply { delete() }
        Store(file.path).run {
            add("Dune (2021)" to null)
            match(prepare().values.single(), 7)
            setOpinion(MediaType.MOVIE, 7, Opinion(listed = true))
            close()
        }
        val store = Store(file.path)
        assertEquals(1, store.versions(MediaType.MOVIE, 7).size)
        store.add("Dune (2021) 4K" to null)
        assertEquals(emptyList(), store.adoptTwins(store.prepare().values.toList()))
        assertEquals(TitleCount(1, 0), store.size())
        store.eraseSources()
        assertEquals(emptyList(), store.sources())
        assertTrue(store.opinionOf(MediaType.MOVIE, 7).listed)
        store.close()
        file.delete()
    }
}
