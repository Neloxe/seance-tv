package tv.seance

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
    }
}
