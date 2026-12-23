package tv.seance

import android.app.Application
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cache
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import tv.seance.core.Catalog
import tv.seance.core.Foyer
import tv.seance.core.Library
import tv.seance.core.SourceClient
import tv.seance.core.TmdbCatalog
import tv.seance.core.httpFetch
import tv.seance.core.throttled
import java.util.concurrent.TimeUnit

class SeanceApp : Application(), SingletonImageLoader.Factory {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings by lazy { Settings(this) }
    val http by lazy { OkHttpClient.Builder().cache(Cache(cacheDir.resolve("tmdb"), 60L shl 20)).build() }
    val sources by lazy { SourceClient(http) }
    val library by lazy {
        val uhd = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).supportedModes.any { it.physicalHeight >= 2160 }
        Library(getDatabasePath("library.db").apply { parentFile!!.mkdirs() }.path, scope, sources, Vault::seal, Vault::source, uhd).also { it.use(fetches(settings.tmdbKey)) }
    }
    val state by lazy { AppState(this) }
    val updates by lazy { Updates(this) }
    val foyer by lazy {
        // L'émulateur joint l'ordinateur à cette adresse : seule exception au HTTPS, pour les essais.
        Foyer(BuildConfig.HOME_URL, BuildConfig.HOME_KEY, http, HomeOnTv(this), scope, trial = BuildConfig.HOME_URL.startsWith("http://10.0.2.2:"))
    }
    val door by lazy { Door(this) }
    /** L'app est à l'écran. */
    var visible = false

    /** null tant qu'aucune clé TMDB n'est enregistrée. */
    var catalog: Catalog? = null
        private set

    private fun fetches(key: String?): Pair<tv.seance.core.FetchJson, Catalog>? {
        val found = key?.let {
            catalog = TmdbCatalog(httpFetch(http, it, api = BuildConfig.TMDB_API))
            throttled(httpFetch(http, it, cached = false, api = BuildConfig.TMDB_API)) to catalog!!
        }
        if (found == null) catalog = null
        return found
    }

    private fun Library.use(found: Pair<tv.seance.core.FetchJson, Catalog>?) = use(found?.first, found?.second)

    /** Vérifie la clé avant de l'enregistrer. */
    suspend fun useKey(key: String) {
        TmdbCatalog(httpFetch(http, key, cached = false, api = BuildConfig.TMDB_API)).check()
        withContext(Dispatchers.Main) {
            settings.tmdbKey = key
            library.use(fetches(key))
        }
    }

    fun dropKey() {
        settings.tmdbKey = null
        library.use(fetches(null))
    }

    override fun newImageLoader(context: Context): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory({ http.newBuilder().cache(null).build() })) }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.25).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("images").toOkioPath()).maxSizeBytes(250L shl 20).build() }
        .build()

    override fun onCreate() {
        super.onCreate()
        val daily = PeriodicWorkRequestBuilder<RefreshWorker>(24, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(24, TimeUnit.HOURS).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("actualisation", ExistingPeriodicWorkPolicy.KEEP, daily)
    }
}

val Context.app: SeanceApp get() = applicationContext as SeanceApp

/** Chaque jour, télé allumée ou en veille : relit les sources, identifie les nouveautés et cherche les nouveaux épisodes. */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext.app
        val library = app.library
        // Une seconde connexion couperait le film en cours chez beaucoup de fournisseurs.
        if (library.playing.value) return Result.retry()
        // Le foyer d'abord : il peut avoir de nouveaux identifiants, sans lesquels la relecture échouerait.
        if (app.foyer.enabled) withContext(Dispatchers.Main) {
            app.foyer.refresh()
            if (!app.visible) app.foyer.pause()
        }
        val sources = library.shelf.read { sources() }
        val done = sources.map { runCatching { library.refresh(it.id, quiet = true) }.isSuccess }
        library.checkSeries()
        // Le système laisse dix minutes ; le reste reprendra à la prochaine ouverture.
        withTimeoutOrNull(8 * 60_000L) { library.status.first { it != null && it.activity == null } }
        return if (done.all { it }) Result.success() else Result.retry()
    }
}
