package tv.seance.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay

private const val PLAYER = "https://www.youtube-nocookie.com/embed/"

/** Le lecteur YouTube sans son habillage, cadré sans ses bandes noires. Un seul navigateur sert à toutes les bandes-annonces : le créer est lent. */
@SuppressLint("SetJavaScriptEnabled", "StaticFieldLeak")
private object Player {
    private var web: WebView? = null
    var onPlaying: () -> Unit = {}
    var onEnd: () -> Unit = {}
    var onFraming: (Float) -> Unit = {}
    private var whole = false

    class Bridge {
        @JavascriptInterface fun playing() = post { onPlaying() }
        @JavascriptInterface fun ended() = post { onEnd() }
        /** Où finit l'image, en part de la hauteur : dessous, il n'y a que du noir. */
        @JavascriptInterface fun framing(bottom: Double) = post { onFraming(bottom.toFloat()) }
        private fun post(action: () -> Unit) { web?.post(action) }
    }

    fun view(context: Context): WebView = web ?: WebView(context.applicationContext).also { view ->
        web = view
        val script = context.assets.open("player.js").bufferedReader().readText()
        view.setBackgroundColor(Color.TRANSPARENT)
        // Une vidéo n'a rien à choisir : la télécommande reste aux boutons.
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        view.settings.run {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        view.addJavascriptInterface(Bridge(), "Seance")
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith(PLAYER)) view.evaluateJavascript("window.seanceWhole = $whole;$script", null)
            }
            // Aucun lien ne quitte le lecteur.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.isForMainFrame && !request.url.toString().startsWith(PLAYER)
        }
    }

    fun play(context: Context, key: String, whole: Boolean) {
        this.whole = whole
        val view = view(context)
        view.onResume()
        // YouTube refuse les lecteurs qui ne s'identifient pas.
        view.loadUrl("$PLAYER$key?autoplay=1&controls=0&rel=0&iv_load_policy=3&disablekb=1&fs=0&playsinline=1&hl=fr", mapOf("Referer" to "https://seance.tv.app/"))
    }

    fun stop() {
        web?.run {
            loadUrl("about:blank")
            onPause()
            (parent as? ViewGroup)?.removeView(this)
        }
    }
}

@Composable
fun TrailerView(
    key: String, modifier: Modifier, onPlaying: () -> Unit, onEnd: () -> Unit,
    /** Reçoit la fin de l'image dans le cadre. Sans lui, la vidéo reste entière et centrée. */
    onFraming: ((Float) -> Unit)? = null
) {
    val playing by rememberUpdatedState(onPlaying)
    val end by rememberUpdatedState(onEnd)
    val framing by rememberUpdatedState(onFraming)
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { end() }
    AndroidView(
        { context ->
            FrameLayout(context).apply {
                val view = Player.view(context)
                (view.parent as? ViewGroup)?.removeView(view)
                addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                Player.onPlaying = { playing() }
                Player.onEnd = { end() }
                Player.onFraming = { framing?.invoke(it) }
                Player.play(context, key, whole = onFraming == null)
            }
        },
        modifier,
        onRelease = { frame -> if (Player.view(frame.context).parent === frame) Player.stop() }
    )
}

/** Bande-annonce en plein écran. */
@Composable
fun TrailerScreen(key: String) {
    val state = LocalApp.current.state
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(15_000)
        if (!ready) {
            state.pop()
            state.say("Cette bande-annonce ne répond pas")
        }
    }
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        TrailerView(key, Modifier.fillMaxSize(), { ready = true }, { state.pop() })
        if (!ready) Hall(110.dp, scene = Scenes.leader)
        // Retient la télécommande sur cet écran.
        Tile({ state.pop() }, Modifier.fillMaxSize(), "Fermer la bande-annonce", ring = androidx.compose.ui.graphics.Color.Transparent, initial = true) {}
    }
}
