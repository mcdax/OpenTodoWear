package de.mcdax.wristlist

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where the last known state and the changes the server does not have yet survive a restart. */
interface Store {
    fun snapshot(): Snapshot?
    fun save(snapshot: Snapshot)
    fun queue(): List<Op>
    fun saveQueue(ops: List<Op>)
    fun clear()
}

/** JSON files in the app's private storage, replaced as a whole so that a crash never leaves half a file. */
class FileStore(dir: File) : Store {
    private val snapshotFile = AtomicFile(File(dir, "snapshot.json"))
    private val queueFile = AtomicFile(File(dir, "queue.json"))

    private var closed = false

    @Synchronized override fun snapshot() = read(snapshotFile, Snapshot.serializer())
    @Synchronized override fun save(snapshot: Snapshot) = write(snapshotFile, Snapshot.serializer(), snapshot)
    @Synchronized override fun queue() = read(queueFile, ListSerializer(Op.serializer())).orEmpty()
    @Synchronized override fun saveQueue(ops: List<Op>) = write(queueFile, ListSerializer(Op.serializer()), ops)
    @Synchronized override fun clear() {
        snapshotFile.delete()
        queueFile.delete()
    }

    /** From here on nothing can be written: a sync that is just being cancelled must not bring back what the next account must not see. */
    @Synchronized fun close() {
        closed = true
    }

    private fun <T> read(file: AtomicFile, type: KSerializer<T>): T? = try {
        AppJson.decodeFromString(type, file.readFully().decodeToString())
    } catch (_: FileNotFoundException) {
        null
    } catch (e: Exception) {
        android.util.Log.w(LOG, "Unreadable ${file.baseFile.name}", e)
        null
    }

    private fun <T> write(file: AtomicFile, type: KSerializer<T>, value: T) {
        if (closed) throw java.io.IOException("closed")
        val out = file.startWrite()
        try {
            out.write(AppJson.encodeToString(type, value).encodeToByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }
}

internal const val LOG = "Wristlist"

/** The signed-in account. */
data class Account(val server: HttpUrl, val email: String, val token: String, val tokenId: String, val userId: String)

/**
 * After sign-in keeps only an API token of its own, never the password. The token is stored encrypted with a key
 * from the Android Keystore; address and e-mail are not secret and are stored in plain text.
 */
class AccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("account", Context.MODE_PRIVATE)

    /** Name of this installation in the server's change log. */
    val device: String
        get() = prefs.getString("device", null) ?: "wristlist-${UUID.randomUUID()}".also { prefs.edit().putString("device", it).apply() }

    /** Address and e-mail of the last sign-in, to fill the form with. */
    val lastServer: String get() = prefs.getString("server", "").orEmpty()
    val lastEmail: String get() = prefs.getString("email", "").orEmpty()

    /** [account] is the one whose tasks are stored here, even if its token can no longer be read. */
    fun isLast(account: Account) = lastServer == account.server.toString() && prefs.getString("userId", null) == account.userId

    /** Not for the main thread, see [save]. */
    fun load(): Account? {
        val stored = prefs.getString("token", null) ?: return null
        val server = lastServer.toHttpUrlOrNull() ?: return null
        val token = try {
            decrypt(stored)
        } catch (e: Exception) {
            // Keystore key gone (e.g. after the screen lock was reset): sign in again.
            android.util.Log.w(LOG, "Token no longer readable", e)
            return null
        }
        return Account(server, lastEmail, token, prefs.getString("tokenId", "").orEmpty(), prefs.getString("userId", "").orEmpty())
    }

    /** Reads and writes the disk and the Keystore: not for the main thread. */
    fun save(account: Account) {
        val saved = prefs.edit()
            .putString("server", account.server.toString())
            .putString("email", account.email)
            .putString("token", encrypt(account.token))
            .putString("tokenId", account.tokenId)
            .putString("userId", account.userId)
            .commit()
        if (!saved) throw java.io.IOException("account not saved")
    }

    fun clear() {
        val name = device
        prefs.edit().clear().putString("device", name).commit()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val data = cipher.doFinal(plain.toByteArray())
        return b64(cipher.iv) + ":" + b64(data)
    }

    private fun decrypt(stored: String): String {
        val (iv, data) = stored.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return String(cipher.doFinal(data))
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private companion object {
        const val KEY_ALIAS = "api_token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** What the user can set on the watch. */
data class Settings(
    val accent: Accent = Accent.RED,
    val dailyGoal: Int = 5,
    val weeklyGoal: Int = 25,
    val backgroundSync: Boolean = true,
)

class SettingsStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(
        Settings(
            accent = Accent.entries.firstOrNull { it.name == prefs.getString("accent", null) } ?: Accent.RED,
            dailyGoal = prefs.getInt("dailyGoal", 5),
            weeklyGoal = prefs.getInt("weeklyGoal", 25),
            backgroundSync = prefs.getBoolean("backgroundSync", true),
        )
    )
    val flow: StateFlow<Settings> = state

    fun update(change: (Settings) -> Settings) {
        val s = change(state.value)
        state.value = s
        prefs.edit()
            .putString("accent", s.accent.name)
            .putInt("dailyGoal", s.dailyGoal)
            .putInt("weeklyGoal", s.weeklyGoal)
            .putBoolean("backgroundSync", s.backgroundSync)
            .apply()
    }

    companion object {
        @Volatile private var instance: SettingsStore? = null
        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) { instance ?: SettingsStore(context.applicationContext).also { instance = it } }
    }
}
