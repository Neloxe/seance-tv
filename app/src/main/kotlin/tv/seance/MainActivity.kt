package tv.seance

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import kotlinx.coroutines.launch
import tv.seance.ui.App

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App(app) }
    }

    override fun onStart() {
        super.onStart()
        app.library.resume()
        app.updates.check()
        app.visible = true
        app.scope.launch { app.foyer.refresh() }
    }

    override fun onStop() {
        super.onStop()
        app.visible = false
        app.foyer.pause()
    }
}
