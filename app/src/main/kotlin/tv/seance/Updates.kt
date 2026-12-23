package tv.seance

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import tv.seance.core.filled
import tv.seance.core.int
import tv.seance.core.json
import tv.seance.core.obj
import tv.seance.core.text
import java.io.IOException
import java.security.MessageDigest

/** Ce que décrit `tv.json`, déposé avec chaque version. */
class Release(val code: Int, val name: String, val file: String, val sha256: String, val notes: String)

/** Va chercher la dernière version publiée. Android refuse de lui-même un fichier qui n'a pas notre signature. */
class Updates(private val app: SeanceApp) {
    sealed interface Step {
        data object UpToDate : Step
        data object Checking : Step
        data object Unreachable : Step
        class Loading(val release: Release, val share: Float) : Step
        class Ready(val release: Release) : Step
        class Installing(val release: Release) : Step
    }

    val enabled = BuildConfig.UPDATES.isNotEmpty()
    var step by mutableStateOf<Step>(Step.Checking)
        private set
    /** Pourquoi l'installation n'a pas abouti. */
    var trouble by mutableStateOf<String?>(null)
        private set
    /** Version que cette télé n'a pas su installer : on la laisse de côté jusqu'à la prochaine ouverture, pour ne bloquer personne. */
    private var skipped by mutableStateOf(0)
    private var started = 0
    private var job: Job? = null
    /** Depuis l'allumage : l'heure affichée d'une télé peut changer d'un coup. */
    private var checkedAt = -SOON
    private var watch: Job? = null
    private val http by lazy { app.http.newBuilder().cache(null).build() }
    /** Tentative en cours ; ce qui arrive des précédentes ne compte plus. */
    var session = -1
        private set
    private val file = app.cacheDir.resolve("mise-a-jour.apk")

    /** Version à installer avant d'aller plus loin. */
    val due: Release? get() = when (val now = step) {
        is Step.Ready -> now.release
        is Step.Installing -> now.release
        else -> null
    }?.takeIf { it.code != skipped }

    /** Une seule fois par version : si Android ou la personne refuse, un bouton attend. */
    fun installOnce() {
        val release = due ?: return
        if (started == release.code) return
        started = release.code
        install()
    }

    /** L'installation est partie d'elle-même puis s'est arrêtée : la suite demande un geste. */
    val stopped: Boolean get() = step is Step.Ready && started == due?.code
    fun skip() { skipped = due?.code ?: return }

    /** À chaque ouverture : la télé garde souvent l'app en mémoire, et une réponse d'hier ne dit rien d'aujourd'hui. Puis de temps en temps, sans rien montrer. */
    fun watch() {
        if (!enabled) return
        watch?.cancel()
        watch = app.scope.launch {
            // Un simple aller-retour ne vaut pas une nouvelle recherche.
            if (SystemClock.elapsedRealtime() - checkedAt >= SOON) check(asked = true)
            while (true) {
                job?.join()
                delay(if (step is Step.Unreachable) SOON else EVERY)
                check()
            }
        }
    }
    fun pause() { watch?.cancel() }

    /** `asked` : on montre la recherche et son résultat. */
    fun check(asked: Boolean = false) {
        if (!enabled || job?.isActive == true || step is Step.Installing) return
        job = app.scope.launch {
            val before = step
            // Déjà prête à installer : elle le reste pendant qu'on regarde s'il y a mieux.
            if (asked && before !is Step.Ready) step = Step.Checking
            try {
                val release = withContext(Dispatchers.IO) { open("tv.json").use { read(it.body!!.string()) } }
                checkedAt = SystemClock.elapsedRealtime()
                if (release.code <= BuildConfig.VERSION_CODE) {
                    file.delete()
                    step = Step.UpToDate
                    return@launch
                }
                if (withContext(Dispatchers.IO) { !file.exists() || hash() != release.sha256 }) {
                    // Jamais pendant un film : il a besoin de tout le débit.
                    app.library.playing.first { !it }
                    download(release)
                }
                step = Step.Ready(release)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w("seance", "mise à jour", failure)
                step = if (before is Step.Ready) before else Step.Unreachable
            }
        }
    }

    private fun read(text: String): Release {
        val o = json.parseToJsonElement(text).obj
        fun need(key: String) = o.filled(key) ?: throw IOException("tv.json : $key manque")
        return Release(o.int("code") ?: throw IOException("tv.json : code manque"), need("name"), need("file"), need("sha256"), o.text("notes").orEmpty())
    }

    private fun open(name: String): Response {
        val response = http.newCall(Request.Builder().url("${BuildConfig.UPDATES}/$name").build()).execute()
        if (!response.isSuccessful) response.use { throw IOException("HTTP ${it.code}") }
        return response
    }

    private suspend fun download(release: Release) {
        step = Step.Loading(release, 0f)
        withContext(Dispatchers.IO) {
            open(release.file).use { response ->
                val total = response.body!!.contentLength()
                var done = 0L
                var shown = 0
                response.body!!.byteStream().use { from ->
                    file.outputStream().use { to ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            ensureActive()
                            val n = from.read(buffer)
                            if (n < 0) break
                            to.write(buffer, 0, n)
                            done += n
                            val percent = if (total > 0) (done * 100 / total).toInt() else 0
                            if (percent != shown) {
                                shown = percent
                                withContext(Dispatchers.Main) { step = Step.Loading(release, percent / 100f) }
                            }
                        }
                    }
                }
            }
            if (hash() != release.sha256) {
                file.delete()
                throw IOException("fichier abîmé")
            }
        }
    }

    private fun hash(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Android ferme l'app pour la remplacer ; [InstallActivity] reçoit la suite et la rouvre quand le système le permet. */
    fun install() {
        val ready = step as? Step.Ready ?: return
        step = Step.Installing(ready.release)
        trouble = null
        app.scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val installer = app.packageManager.packageInstaller
                    // Une tentative abandonnée garderait sa copie du fichier.
                    session = -1
                    installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                        setAppPackageName(app.packageName)
                        setSize(file.length())
                        if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                    val id = installer.createSession(params)
                    session = id
                    installer.openSession(id).use { session ->
                        session.openWrite("seance", 0, file.length()).use { to ->
                            file.inputStream().use { it.copyTo(to) }
                            session.fsync(to)
                        }
                        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                        val next = PendingIntent.getActivity(app, id, Intent(app, InstallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK), PendingIntent.FLAG_UPDATE_CURRENT or mutable)
                        session.commit(next.intentSender)
                    }
                }
            } catch (failure: Exception) {
                Log.w("seance", "installation", failure)
                failed("La mise à jour n’a pas pu s’installer")
            }
        }
    }

    fun failed(text: String?) {
        (step as? Step.Installing)?.let { step = Step.Ready(it.release) }
        trouble = text
    }

    private companion object { 
        const val EVERY = 3600_000L
        const val SOON = 60_000L
    }
}

/** Sans image, fermée aux autres apps : Android y dépose l'avancée de l'installation. */
class InstallActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        // Après une réussite l'app vient de redémarrer : elle ne connaît plus sa tentative.
        val stale = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != app.updates.session
        if (status == PackageInstaller.STATUS_SUCCESS || !stale) when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                // Si l'on refuse, l'écran de mise à jour garde son bouton.
                app.updates.failed(null)
                runCatching { startActivity(ask) }.onFailure { app.updates.failed("Cette télé n’autorise pas l’installation") }
            }
            PackageInstaller.STATUS_SUCCESS -> startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            else -> {
                Log.w("seance", "installation $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                app.updates.failed(if (status == PackageInstaller.STATUS_FAILURE_ABORTED) null else if (status == PackageInstaller.STATUS_FAILURE_STORAGE) "La télé n’a plus assez de place pour la mise à jour" else "La mise à jour n’a pas pu s’installer")
            }
        }
        finish()
    }
}
