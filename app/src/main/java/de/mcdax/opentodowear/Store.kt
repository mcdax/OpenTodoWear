package de.mcdax.opentodowear

import android.content.Context
import android.content.SharedPreferences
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
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where the last known state and the changes the server does not have yet survive a restart. */
interface Store {
    fun snapshot(): Snapshot?
    fun save(snapshot: Snapshot)
    /** Throws [UnreadableQueue] once if there are changes that cannot be read; they are then kept aside. */
    fun queue(): List<Op>
    fun saveQueue(ops: List<Op>)
}

/** Changes that were not sent yet are stored but cannot be read: not the same as having none. */
class UnreadableQueue(cause: Throwable) : java.io.IOException(cause)

/** JSON files in [dir], replaced as a whole so that a crash never leaves half a file. */
class FileStore(private val dir: File) : Store {
    private val snapshotFile = AtomicFile(File(dir, "snapshot.json"))
    private val queueFile = AtomicFile(File(dir, "queue.json"))

    /** An unreadable queue; the next start tries again, perhaps with a newer version of the app. */
    private val asideFile = File(dir, "queue.unreadable.json")

    private var closed = false

    @Synchronized override fun snapshot() = read(snapshotFile, Snapshot.serializer())
    @Synchronized override fun save(snapshot: Snapshot) = write(snapshotFile, Snapshot.serializer(), snapshot)

    @Synchronized override fun queue(): List<Op> {
        val ops = try {
            decode(queueFile.readFully())
        } catch (_: FileNotFoundException) {
            emptyList()
        } catch (e: Exception) {
            log("Unreadable queue", e)
            queueFile.baseFile.renameTo(asideFile)
            throw UnreadableQueue(e)
        }
        if (closed || !asideFile.exists()) return ops
        val rescued = runCatching { decode(asideFile.readBytes()) }.getOrNull() ?: return ops
        // Older than everything in the queue. Written before the file goes: a crash in between only finds them twice.
        return (rescued + ops).distinctBy { it.opId }.also {
            saveQueue(it)
            asideFile.delete()
        }
    }

    /** How many changes would be lost without this store. */
    @Synchronized fun waiting(): Int = runCatching { queue().size }.getOrDefault(0) + if (asideFile.exists()) 1 else 0

    private fun decode(bytes: ByteArray) = AppJson.decodeFromString(ListSerializer(Op.serializer()), bytes.decodeToString())

    @Synchronized override fun saveQueue(ops: List<Op>) = write(queueFile, ListSerializer(Op.serializer()), ops)

    /** From here on nothing can be written: a sync that is just being cancelled must not bring back what the next account must not see. */
    @Synchronized fun close() {
        closed = true
    }

    private fun <T> read(file: AtomicFile, type: KSerializer<T>): T? = try {
        AppJson.decodeFromString(type, file.readFully().decodeToString())
    } catch (_: FileNotFoundException) {
        null
    } catch (e: Exception) {
        log("Unreadable ${file.baseFile.name}", e)
        null
    }

    private fun <T> write(file: AtomicFile, type: KSerializer<T>, value: T) {
        if (closed) throw java.io.IOException("closed")
        dir.mkdirs()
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

internal const val LOG = "OpenTodoWear"

/**
 * The signed-in account. [refresh]: only of a device that was signed in in the browser; its [token] works until [expiresAt]
 * and is then renewed, see [Access]. Without it the token lasts.
 */
data class Account(
    val server: HttpUrl, val email: String, val token: String, val tokenId: String, val userId: String,
    val refresh: String = "", val expiresAt: Long = 0,
)

/** Names the data of one user on one server; no two accounts share it. */
internal fun accountKey(server: String, userId: String): String =
    MessageDigest.getInstance("SHA-256").digest("$server\n$userId".toByteArray()).joinToString("") { "%02x".format(it) }

internal val Account.key: String get() = accountKey(server.toString(), userId)

/**
 * After sign-in keeps only an API token or the access of a device, never the password. Both are stored encrypted with a
 * key from the Android Keystore; address and e-mail are not secret and are stored in plain text.
 *
 * Whatever reads and then writes does so alone: a sign-in, a sync and the clean-up of unused access can come together.
 */
class AccountStore internal constructor(private val prefs: SharedPreferences, private val safe: Safe) {
    constructor(context: Context) : this(context.getSharedPreferences("account", Context.MODE_PRIVATE), KeystoreSafe())

    /** Name of this installation in the server's change log. */
    val device: String
        @Synchronized get() = prefs.getString("device", null) ?: "opentodowear-${UUID.randomUUID()}".also { prefs.edit().putString("device", it).apply() }

    /** Address and e-mail of the last sign-in, to fill the form with. */
    val lastServer: String get() = prefs.getString("server", "").orEmpty()
    val lastEmail: String get() = prefs.getString("email", "").orEmpty()

    /** The account whose tasks are stored here, even if its token can no longer be read. */
    val lastKey: String? get() = prefs.getString("userId", null)?.let { accountKey(lastServer, it) }

    /** Not for the main thread, see [save]. */
    @Synchronized fun load(): Account? {
        val stored = prefs.getString("token", null) ?: return null
        val server = lastServer.toHttpUrlOrNull() ?: return null
        val (token, refresh) = try {
            safe.decrypt(stored) to prefs.getString("refresh", null)?.let(safe::decrypt).orEmpty()
        } catch (e: Exception) {
            // Keystore key gone (e.g. after the screen lock was reset): sign in again.
            log("Token no longer readable", e)
            return null
        }
        return Account(
            server, lastEmail, token, prefs.getString("tokenId", "").orEmpty(), prefs.getString("userId", "").orEmpty(),
            refresh, prefs.getString("expires", null)?.toLongOrNull() ?: 0,
        )
    }

    /**
     * Stores [account] and, if there is one, the [key] of its encryption; if that fails, everything stays as it was.
     * Reads and writes the disk and the Keystore: not for the main thread.
     */
    @Synchronized fun save(account: Account, key: AccountKey? = null) {
        val token = tokenOf(account)
        val vault = key?.let { safe.encrypt(it.write()) }
        val other = account.key != lastKey
        change {
            if (vault != null) putString("vault", vault) else if (other) remove("vault")
            putString("server", account.server.toString())
            putString("email", account.email)
            token()
            putString("tokenId", account.tokenId)
            putString("userId", account.userId)
            remove(SPARE + account.tokenId)
        }
    }

    /** The access of [account] was renewed. Does nothing if it is no longer signed in. Not for the main thread. */
    @Synchronized fun renewed(account: Account) {
        if (prefs.getString("tokenId", null) == account.tokenId) change(tokenOf(account))
    }

    private fun tokenOf(account: Account): SharedPreferences.Editor.() -> Unit {
        val token = safe.encrypt(account.token)
        val refresh = account.refresh.ifEmpty { null }?.let(safe::encrypt)
        return {
            putString("token", token)
            if (refresh != null) putString("refresh", refresh) else remove("refresh")
            if (refresh != null) putString("expires", account.expiresAt.toString()) else remove("expires")
        }
    }

    /** All of [edit] or, with an exception, nothing: after a failed commit the preferences would keep the new values in memory. */
    @Synchronized private fun change(edit: SharedPreferences.Editor.() -> Unit) {
        val before = prefs.all
        if (prefs.edit().apply(edit).commit()) return
        prefs.edit().apply {
            (prefs.all.keys - before.keys).forEach(::remove)
            for ((name, value) in before) putString(name, value as String)
        }.commit()
        throw java.io.IOException("account not saved")
    }

    /**
     * Remembers access that a server has just given to this app. Until [save] takes it over it is of no use to anybody; if
     * the app ends in between, the next start finds it in [spares] and can end it.
     */
    @Synchronized fun keepSpare(account: Account) {
        val stored = safe.encrypt(listOfNotNull(account.server, account.token, account.refresh.ifEmpty { null }).joinToString("\n"))
        change { putString(SPARE + account.tokenId, stored) }
    }

    /** What can only not be read at the moment stays for the next start: the access is still valid. */
    @Synchronized fun spares(): List<Account> = prefs.all.filterKeys { it.startsWith(SPARE) }.mapNotNull { (name, stored) ->
        try {
            val lines = safe.decrypt(stored as String).split("\n")
            val server = lines.first().toHttpUrlOrNull()
            require(server != null && lines.size in 2..3)
            Account(server, email = "", lines[1], name.removePrefix(SPARE), userId = "", refresh = lines.getOrElse(2) { "" })
        } catch (e: Exception) {
            log("Unused token not readable", e)
            // Encrypted with a key that is gone, or not what [keepSpare] has written.
            if (e is AEADBadTagException || e is IllegalArgumentException) prefs.edit().remove(name).apply()
            null
        }
    }

    /** The access of [account] has ended. */
    @Synchronized fun forgetSpare(account: Account) = prefs.edit().remove(SPARE + account.tokenId).apply()

    /** The key of an encrypted account, stored like the token. Whoever is signed in by now does not get that of [account]. */
    fun keyStorage(account: Account): KeyStorage = object : KeyStorage {
        private val mine = account.key

        override fun loadKey(): AccountKey? {
            synchronized(this@AccountStore) {
                val stored = prefs.getString("vault", null)?.takeIf { lastKey == mine } ?: return null
                return runCatching { AccountKey.read(safe.decrypt(stored)) }.onFailure { log("Key no longer readable", it) }.getOrNull()
            }
        }

        override fun saveKey(key: AccountKey?) {
            synchronized(this@AccountStore) {
                if (lastKey != mine) return
                val vault = key?.let { safe.encrypt(it.write()) }
                change { if (vault == null) remove("vault") else putString("vault", vault) }
            }
        }
    }

    /** The token is of no use afterwards, even if the file itself cannot be changed. */
    @Synchronized fun clear() {
        val name = device
        val gone = prefs.all.keys.filterNot { it.startsWith(SPARE) }
        if (prefs.edit().apply { gone.forEach(::remove) }.putString("device", name).commit()) return
        log("Account not removed; removing its key")
        runCatching(safe::destroy).onFailure { log("Key not removed", it) }
    }

    private companion object {
        const val SPARE = "spare."
    }
}

/** Makes texts unreadable outside this app. */
internal interface Safe {
    fun encrypt(plain: String): String
    fun decrypt(stored: String): String

    /** Nothing encrypted before can be read afterwards. */
    fun destroy()
}

private class KeystoreSafe : Safe {
    override fun destroy() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)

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

    override fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val data = cipher.doFinal(plain.toByteArray())
        return b64(cipher.iv) + ":" + b64(data)
    }

    override fun decrypt(stored: String): String {
        val parts = stored.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        require(parts.size == 2)
        val (iv, data) = parts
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
    val look: Look = Look(),
    val dailyGoal: Int = 5,
    val weeklyGoal: Int = 25,
    val backgroundSync: Boolean = true,
    val startToday: Boolean = true,
    val showTime: Boolean = true,
    val habitsLast: Boolean = false,
    val tileTimes: Boolean = true,
    val tileAddToday: Boolean = true,
    val shortcutSpeech: Boolean = false,
    val undoSeconds: Int = 7,
    val putOffMinutes: Int = 30,
    val syncMinutes: Int = 30,
    val titleInNotification: Boolean = true,
    val reminders: Boolean = true,
)

class SettingsStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(
        Settings(
            look = Look.read { prefs.getString(it, null) },
            dailyGoal = prefs.getInt("dailyGoal", 5),
            weeklyGoal = prefs.getInt("weeklyGoal", 25),
            backgroundSync = prefs.getBoolean("backgroundSync", true),
            startToday = prefs.getBoolean("startToday", true),
            showTime = prefs.getBoolean("showTime", true),
            habitsLast = prefs.getBoolean("habitsLast", false),
            tileTimes = prefs.getBoolean("tileTimes", true),
            tileAddToday = prefs.getBoolean("tileAddToday", true),
            shortcutSpeech = prefs.getBoolean("shortcutSpeech", false),
            undoSeconds = prefs.getInt("undoSeconds", 7),
            putOffMinutes = prefs.getInt("putOffMinutes", 30),
            syncMinutes = prefs.getInt("syncMinutes", 30),
            titleInNotification = prefs.getBoolean("titleInNotification", true),
            reminders = prefs.getBoolean("reminders", true),
        )
    )
    val flow: StateFlow<Settings> = state

    /** Whether the app has offered by itself to allow notifications and exact alarms; it does so only once. */
    var askedToNotify: Boolean
        get() = prefs.getBoolean("askedToNotify", false)
        set(value) = prefs.edit().putBoolean("askedToNotify", value).apply()

    fun update(change: (Settings) -> Settings) {
        val s = change(state.value)
        state.value = s
        prefs.edit()
            .apply { s.look.stored().forEach(::putString) }
            .putInt("dailyGoal", s.dailyGoal)
            .putInt("weeklyGoal", s.weeklyGoal)
            .putBoolean("backgroundSync", s.backgroundSync)
            .putBoolean("startToday", s.startToday)
            .putBoolean("showTime", s.showTime)
            .putBoolean("habitsLast", s.habitsLast)
            .putBoolean("tileTimes", s.tileTimes)
            .putBoolean("tileAddToday", s.tileAddToday)
            .putBoolean("shortcutSpeech", s.shortcutSpeech)
            .putInt("undoSeconds", s.undoSeconds)
            .putInt("putOffMinutes", s.putOffMinutes)
            .putInt("syncMinutes", s.syncMinutes)
            .putBoolean("titleInNotification", s.titleInNotification)
            .putBoolean("reminders", s.reminders)
            .apply()
    }

    companion object {
        @Volatile private var instance: SettingsStore? = null
        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) { instance ?: SettingsStore(context.applicationContext).also { instance = it } }
    }
}
