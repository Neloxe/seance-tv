package tv.seance

import android.os.Build
import android.provider.Settings.Global
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.seance.core.Failure
import tv.seance.core.HomeHost
import tv.seance.core.SeanceError
import tv.seance.core.SourceInput
import tv.seance.core.httpUrl

fun nameOf(input: SourceInput): String = httpUrl(
    when (input) {
        is SourceInput.Xtream -> input.server
        is SourceInput.M3u -> input.url
    }
).host

/** Ce que le foyer lit et change sur cette télé. Son dossier est chiffré, comme les identifiants. */
class HomeOnTv(private val app: SeanceApp) : HomeHost {
    private val file = app.filesDir.resolve("foyer.bin")

    override val deviceName: String get() = Global.getString(app.contentResolver, Global.DEVICE_NAME)?.ifBlank { null } ?: Build.MODEL ?: "Télé"
    override suspend fun read(): String? = withContext(Dispatchers.IO) { if (file.exists()) runCatching { Vault.open(file.readBytes()) }.getOrNull() else null }
    override suspend fun write(text: String?) = withContext(Dispatchers.IO) {
        if (text == null) return@withContext file.delete().let {}
        // Une coupure de courant au mauvais moment ne doit pas déconnecter la télé.
        val next = file.resolveSibling("foyer.new")
        next.writeBytes(Vault.seal(text))
        next.renameTo(file)
        Unit
    }

    override fun nameOf(input: SourceInput): String = tv.seance.nameOf(input)
    override suspend fun sources() = app.library.inputs()
    override suspend fun importSource(id: Long?, input: SourceInput) = if (id == null) app.library.add(nameOf(input), input) else app.library.replace(id, input)
    override suspend fun removeSource(id: Long) {
        app.library.remove(id)
        app.state.reloadAll()
    }

    override fun readKey(): String? = app.settings.tmdbKey
    override suspend fun useKey(key: String) = app.useKey(key)
    override suspend fun dropKey() = app.dropKey()
    override fun playing(): Boolean = app.library.playing.value
}

/** Entrée dans un foyer. La télé et le téléphone montrent la même étape. */
class Door(private val app: SeanceApp) {
    private var typed by mutableStateOf("")
    val email: String get() = typed.ifEmpty { app.foyer.status.value?.email.orEmpty() }
    /** Un code est parti. */
    var sent by mutableStateOf(false)
        private set
    /** On préfère ses propres sources, sans compte. */
    var alone by mutableStateOf(false)

    suspend fun send(address: String) = withContext(Dispatchers.Main) {
        val text = address.trim().lowercase()
        if (!text.contains('@')) throw SeanceError(Failure.HOME_EMAIL)
        val left = app.foyer.sendCode(text)
        typed = text
        sent = left
    }

    suspend fun verify(code: String) = withContext(Dispatchers.Main) {
        app.foyer.verify(email, code)
        sent = false
        typed = ""
    }

    /** Autre adresse, ou renoncement. */
    suspend fun back() = withContext(Dispatchers.Main) {
        val waiting = !sent
        sent = false
        typed = ""
        if (waiting) app.foyer.signOut()
    }
}
