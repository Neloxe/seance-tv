package tv.seance

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import tv.seance.core.SourceInput
import tv.seance.core.json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Chiffre les identifiants avec une clé qui ne quitte pas le composant sécurisé de la télé. */
object Vault {
    private const val NAME = "seance"
    private const val IV = 12

    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(NAME, null) as SecretKey? ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            )
            generateKey()
        }
    }

    private fun cipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    fun seal(text: String): ByteArray = cipher().run { init(Cipher.ENCRYPT_MODE, key); iv + doFinal(text.toByteArray()) }
    fun open(sealed: ByteArray): String =
        cipher().run { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV)); String(doFinal(sealed, IV, sealed.size - IV)) }

    fun seal(input: SourceInput): ByteArray = seal(json.encodeToString(SourceInput.serializer(), input))
    fun source(sealed: ByteArray): SourceInput = json.decodeFromString(SourceInput.serializer(), open(sealed))
}

/** Clé TMDB chiffrée et préférences. */
class Settings(context: Context) {
    private val file = context.filesDir.resolve("tmdb-key.bin")
    private val prefs = context.getSharedPreferences("reglages", Context.MODE_PRIVATE)

    private val key = androidx.compose.runtime.mutableStateOf(runCatching { Vault.open(file.readBytes()) }.getOrNull())
    /** Null si la télé a été réinitialisée : la clé sera redemandée. */
    var tmdbKey: String?
        get() = key.value
        set(value) {
            if (value == null) file.delete() else file.writeBytes(Vault.seal(value))
            key.value = value
        }

    /** Lance les bandes-annonces toutes seules. */
    var trailers: Boolean by Flag("trailers", true)
    /** Langue du son. Avant la 1.9, un simple choix entre version française et version originale. */
    private val sound = androidx.compose.runtime.mutableStateOf(tv.seance.core.AudioChoice.of(prefs.getString("audio", if (prefs.getBoolean("original", false)) "original" else null)))
    var audio: tv.seance.core.AudioChoice
        get() = sound.value
        set(value) {
            sound.value = value
            prefs.edit().putString("audio", value.id).apply()
        }

    /** Lance l'épisode suivant tout seul. */
    var chain: Boolean by Flag("chain", true)

    private inner class Flag(private val name: String, private val default: Boolean) : kotlin.properties.ReadWriteProperty<Settings, Boolean> {
        private val state = androidx.compose.runtime.mutableStateOf(prefs.getBoolean(name, default))
        override fun getValue(thisRef: Settings, property: kotlin.reflect.KProperty<*>): Boolean = state.value
        override fun setValue(thisRef: Settings, property: kotlin.reflect.KProperty<*>, value: Boolean) {
            state.value = value
            prefs.edit().putBoolean(name, value).apply()
        }
    }
}
