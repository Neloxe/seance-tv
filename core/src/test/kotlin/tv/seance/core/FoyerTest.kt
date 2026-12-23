package tv.seance.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.*

class FoyerTest {
    private fun x(server: String, password: String = "p", user: String = "u") = SourceInput.Xtream(server, user, password)
    private fun space(key: String?, vararg inputs: SourceInput) = Space(key, inputs.associateBy(::idOf))
    private fun common(key: String?, vararg inputs: SourceInput) = Common(key?.let(::markOf), inputs.associate { idOf(it) to markOf(it) })

    @Test fun `reconnaît une source comme le fait le Mac`() {
        // Valeurs calculées par l'app pour Mac : les changer couperait les deux apps l'une de l'autre.
        assertEquals("1b120d3fcf76ba266142266bd3562178", idOf(SourceInput.Xtream(" HTTP://Exemple.com:8080/ ", "Zoé", "secret")))
        assertEquals("5b5d7a8acc2859729e3780f2028fe6bd", idOf(SourceInput.M3u(" http://exemple.com/liste.m3u ")))
        val all = space("clé", x("http://a.fr:80", "é\"\\"), SourceInput.M3u("http://b.fr/l.m3u"))
        assertEquals(all, readSpace(writeSpace(all)))
        assertEquals(Space(), readSpace(null))
        assertEquals(Space(), readSpace("""{"key":null,"sources":{"x":{"kind":"m3u-file","path":"/a"}}}"""))
    }

    @Test fun `rapproche la télé et le foyer`() {
        val (a, b) = x("http://a.fr") to x("http://b.fr")
        // Un membre reçoit tout, et garde pour lui ce qu'il a ajouté.
        merge(false, space(null, b), space("k", a), Common(), emptySet()).run {
            assertEquals(listOf(idOf(a)), bring)
            assertEquals("k", key)
            assertEquals(emptyList(), drop)
            assertEquals(setOf(idOf(a)), next.sources.keys)
        }
        // L'administrateur partage ce qu'il a.
        assertEquals(space("k", a, b), merge(true, space("k", b), space(null, a), Common(), emptySet()).next)
        // Retirée du foyer : elle quitte la télé. Effacée ici sans l'avoir demandé : elle revient.
        assertEquals(listOf(idOf(a)), merge(false, space("k", a), space("k"), common("k", a), emptySet()).drop)
        assertEquals(listOf(idOf(a)), merge(true, space("k"), space("k", a), common("k", a), emptySet()).bring)
        assertEquals(emptySet(), merge(true, space("k"), space("k", a), common("k", a), setOf(idOf(a))).next.sources.keys)
        // Nouveau mot de passe : celui du foyer l'emporte, sauf si l'administrateur l'a changé ici.
        val fresh = x("http://a.fr", "nouveau")
        assertEquals(listOf(idOf(a)), merge(false, space("k", a), space("k", fresh), common("k", a), emptySet()).bring)
        assertEquals(space("k", fresh), merge(true, space("k", fresh), space("k", a), common("k", a), emptySet()).next)
        // Une clé retirée d'ici n'y revient pas d'elle-même.
        assertNull(merge(false, space(null), space("k"), common("k"), emptySet()).key)
        assertEquals("k2", merge(true, space("k"), space("k2"), common("k"), emptySet()).key)
    }

    private class Device(override val deviceName: String, var key: String?, vararg inputs: SourceInput) : HomeHost {
        var saved: String? = null
        val held = LinkedHashMap<Long, SourceInput>().apply { inputs.forEachIndexed { i, input -> put(i + 1L, input) } }
        var broken = false
        var film = false
        override suspend fun read() = saved
        override suspend fun write(text: String?) { saved = text }
        override fun nameOf(input: SourceInput) = "source"
        override suspend fun sources() = held.toList()
        override suspend fun importSource(id: Long?, input: SourceInput) {
            if (broken) throw SeanceError(Failure.SOURCE_UNREACHABLE)
            held[id ?: ((held.keys.maxOrNull() ?: 0) + 1)] = input
        }
        override suspend fun removeSource(id: Long) { held -= id }
        override fun readKey() = key
        override suspend fun useKey(key: String) { this.key = key }
        override suspend fun dropKey() { key = null }
        override fun playing() = film
    }

    /** Contre le vrai schéma de la base, avec le service d'essai de l'app pour Mac. Sauté sans son adresse. */
    @Test fun `vit avec le foyer`() = runBlocking {
        val url = System.getenv("SEANCE_FOYER") ?: return@runBlocking println("sauté")
        val codes = File(System.getenv("SEANCE_CODES"))
        val http = OkHttpClient()
        val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + thread)
        fun open(device: Device) = Foyer(url, "publique", http, device, scope, trial = true)
        suspend fun Foyer.enter(email: String) {
            assertTrue(sendCode(email))
            verify(email, codes.readLines().last { it.startsWith(email) }.takeLast(6))
        }
        suspend fun until(what: String, test: () -> Boolean) = try { withTimeout(8000) { while (!test()) delay(20) } } catch (_: Exception) { fail(what) }
        withContext(thread) {
            val run = System.nanoTime().toString().takeLast(6)
            val (chef, lea, tom) = listOf("chef@exemple.fr", "lea$run@exemple.fr", "tom$run@exemple.fr")
            val a = x("http://a$run.fr:80")
            val b = x("http://b$run.fr")
            val salon = Device("Salon", "clé-tmdb", a)
            val fa = open(salon)
            fa.enter(chef)
            until("administrateur relié") { fa.status.value!!.run { state == HomeState.ON && admin && syncedAt != null && !busy } }
            assertEquals("Salon" to "tv", fa.status.value!!.devices.single { it.here }.run { name to platform })
            assertTrue(fa.status.value!!.managed.contains(1))

            // La demande de Léa attend, puis passe.
            val chambre = Device("Chambre", null, b)
            val fb = open(chambre)
            assertFalse(fb.sendCode(lea.uppercase()))
            assertEquals(HomeState.WAITING, fb.status.value!!.state)
            fa.refresh()
            assertTrue(fa.status.value!!.requests.any { it.email == lea })
            fa.invite(lea, 1)
            fb.refresh()
            assertEquals(HomeState.ACCEPTED, fb.status.value!!.state)
            assertFailsWith<SeanceError> { fb.verify(lea, "000000") }.let { assertEquals(Failure.HOME_CODE, it.failure) }
            fb.enter(lea)
            until("sources reçues") { chambre.key == "clé-tmdb" && a in chambre.held.values }
            until("fin") { !fb.status.value!!.busy }
            assertFalse(fb.status.value!!.admin)
            // Ce qu'elle a ajouté reste chez elle.
            assertEquals(1, fb.status.value!!.sharedSources.let { if (b in readSpaceOf(fa, salon)) 0 else 1 })

            // Une place seulement : un deuxième appareil attend, puis prend celle qu'on libère.
            val cuisine = Device("Cuisine", null)
            val fc = open(cuisine)
            fc.enter(lea)
            until("complet") { fc.status.value!!.run { state == HomeState.FULL && devices.size == 1 } }
            fc.disconnect(fc.status.value!!.devices.single().id)
            until("place prise") { fc.status.value!!.state == HomeState.ON && a in cuisine.held.values }
            // La Chambre l'apprend, rend ce qui vient du foyer et garde le reste.
            fb.refresh()
            assertEquals(HomeState.OUT, fb.status.value!!.state)
            assertEquals(Failure.HOME_REMOVED, fb.status.value!!.error)
            assertEquals(listOf<SourceInput>(b), chambre.held.values.toList())
            assertNull(chambre.key)

            // Source en panne : signalée, puis reprise à la demande. Pendant un film, rien ne bouge.
            val c = x("http://c$run.fr")
            salon.held[9] = c
            fa.sourceAdded(c)
            until("partagée") { 9L in fa.status.value!!.managed && !fa.status.value!!.busy }
            cuisine.film = true
            fc.refresh()
            assertFalse(c in cuisine.held.values)
            cuisine.film = false
            cuisine.broken = true
            fc.refresh()
            assertEquals(Failure.SOURCE_UNREACHABLE, fc.status.value!!.failed.single().failure)
            cuisine.broken = false
            fc.refresh(true)
            assertTrue(c in cuisine.held.values)
            assertEquals(emptyList(), fc.status.value!!.failed)

            // Bibliothèque effacée : le foyer la renvoie. Retirée par l'administrateur : elle part partout.
            cuisine.held.clear()
            fc.refresh(true)
            assertEquals(setOf<SourceInput>(a, c), cuisine.held.values.toSet())
            fa.sourceRemoved(c)
            salon.held -= 9
            fa.refresh()
            fc.refresh()
            assertEquals(setOf<SourceInput>(a), cuisine.held.values.toSet())

            // La même source tapée autrement ne fait pas de doublon.
            val bureau = Device("Bureau", null, x("a$run.fr/"))
            val fd = open(bureau)
            fd.enter(chef)
            until("bureau") { fd.status.value!!.run { syncedAt != null && !busy } }
            assertEquals(listOf<SourceInput>(a), bureau.held.values.toList())
            assertEquals(1, fd.status.value!!.managed.size)

            // Redémarrage de l'app, refus, exclusion, départ.
            val again = open(cuisine)
            again.refresh()
            assertEquals(HomeState.ON, again.status.value!!.state)
            val garage = Device("Garage", null)
            val fe = open(garage)
            assertFalse(fe.sendCode(tom))
            fa.refuse(tom)
            fe.refresh()
            assertEquals(HomeState.REFUSED, fe.status.value!!.state)
            fa.exclude(lea)
            again.refresh()
            assertEquals(Failure.HOME_UNINVITED, again.status.value!!.error)
            assertEquals(0, cuisine.held.size)
            fd.signOut()
            assertEquals(HomeState.OUT, fd.status.value!!.state)
            assertEquals(1, bureau.held.size)
            fa.refresh()
            fa.sourceRemoved(a)
            salon.held.clear()
            fa.refresh()
            assertEquals(0, fa.status.value!!.sharedSources)
        }
        thread.close()
    }

    private suspend fun readSpaceOf(foyer: Foyer, admin: Device): Collection<SourceInput> {
        foyer.refresh(true)
        return admin.held.values
    }
}
