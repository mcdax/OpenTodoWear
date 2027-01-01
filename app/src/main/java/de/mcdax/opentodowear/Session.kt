package de.mcdax.opentodowear

import android.content.Context
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Signed in as [account], but [waiting] changes of the account before have not been sent yet. */
class Switching(val account: Account, val key: AccountKey?, val waiting: Int)

/** The account on this watch and its data; one per process, shared by the app, tiles, complications and background sync. */
class Session private constructor(val context: Context) {
    val accounts = AccountStore(context)
    val settings = SettingsStore.get(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** One sign-in, sign-out or switch at a time. */
    private val lock = Mutex()
    private var accountScope: CoroutineScope? = null

    /** Every account has a folder of its own, so that the tasks and unsent changes of one can never reach another. */
    private val folders = File(context.filesDir, "accounts")
    private var store: FileStore? = null

    /** The account whose data is stored here, signed in or not. */
    private var storedKey: String? = null
    private val current = MutableStateFlow<Repository?>(null)
    private val known = MutableStateFlow(false)
    private val asking = MutableStateFlow<Switching?>(null)

    /** Null while nobody is signed in, and until [ready]. */
    val repository: StateFlow<Repository?> = current

    /** The stored account has been read. */
    val ready: StateFlow<Boolean> = known

    /** Waits for an answer: [switchAccount] or [keepAccount]. */
    val switching: StateFlow<Switching?> = asking

    private val welcomed = MutableStateFlow<Account?>(null)

    /** Somebody has just signed in on the server's page and does not see here that it has worked; until [welcome] is over. */
    val signedIn: StateFlow<Account?> = welcomed
    fun welcome() {
        welcomed.value = null
    }

    /** One for everybody who talks to the server as this account, see [Access]. */
    @Volatile private var access: Access? = null
    val account: Account? get() = access?.account

    init {
        // Reading the token needs the Keystore, which can take a while on a watch that has just started.
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                try {
                    storedKey = accounts.lastKey
                    store = storedKey?.let(::storeOf)
                    access = accounts.load()?.let(::accessOf)
                    current.value = access?.let(::open)
                    // From a sign-in that the end of the app has cut off.
                    accounts.spares().forEach(::unused)
                } finally {
                    known.value = true
                }
            }
        }
        // Goals and the look are shown outside the app too.
        scope.launch { settings.flow.drop(1).collect { Surfaces.update(context) } }
    }

    /** The signed-in account's data, once it is known whether there is one. */
    suspend fun repository(): Repository? {
        known.first { it }
        return current.value
    }

    /** How long "Undo" is offered: longer for people who told the system that they need more time. */
    fun undoMs(): Long {
        val chosen = settings.flow.value.undoSeconds * 1_000
        return context.getSystemService(AccessibilityManager::class.java)
            ?.getRecommendedTimeoutMillis(chosen, AccessibilityManager.FLAG_CONTENT_CONTROLS)?.toLong() ?: chosen.toLong()
    }

    private fun storeOf(key: String) = FileStore(File(folders, key))

    /** For a question beside the [repository]. */
    fun apiOf(account: Account) = Api(access?.takeIf { it.account.key == account.key } ?: accessOf(account))

    private fun accessOf(account: Account) = Access(account, accounts::renewed)

    private fun open(access: Access): Repository {
        val account = access.account
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        accountScope = scope
        val store = storeOf(account.key).also { store = it }
        val repo = Repository(
            store, Api(access), accounts.device, scope,
            onWaiting = { BackgroundSync.sendLater(context, undoMs()) }, undoMs = ::undoMs, keys = accounts.keyStorage(account),
        )
        scope.launch { repo.load() }
        val states = repo.state.filter { it.loaded }
        // Tiles and complications show numbers from the lists; only ask the system to redraw when one of them changed.
        scope.launch { states.map { Surfaces.content(repo) }.distinctUntilChanged().collect { Surfaces.update(context) } }
        scope.launch { states.map { it.data.prefs.dayStart }.distinctUntilChanged().drop(1).collect { BackgroundSync.scheduleNewDay(context) } }
        scope.launch { states.map { FocusAlarm.content(repo) }.distinctUntilChanged().collect { FocusAlarm.update(context, repo) } }
        scope.launch {
            // Only the account that is signed in reminds, and that it is only becomes known after this.
            repository.first { it === repo }
            states.map { ReminderAlarm.content(repo) }.distinctUntilChanged().collect { ReminderAlarm.update(context, repo) }
        }
        return repo
    }

    /**
     * After signing in. The same user keeps what is stored and not sent yet, anybody else starts empty; if that would
     * lose changes, [switching] asks first. [key]: of an encrypted account, if it is unlocked already. Throws
     * [NotStored] if the account cannot be written.
     */
    suspend fun start(new: Account, key: AccountKey? = null) = start(new, key, discard = false)

    private suspend fun start(new: Account, key: AccountKey?, discard: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            val waiting = if (new.key == storedKey) 0 else store?.waiting() ?: 0
            if (waiting > 0 && !discard) {
                asking.value = Switching(new, key, waiting)
                return@withLock
            }
            asking.value = null
            val old = access
            accountScope?.cancel()
            store?.close()
            try {
                accounts.save(new, key)
            } catch (e: Exception) {
                store = storedKey?.let(::storeOf)
                current.value = old?.let(::open)
                if (new.token != old?.account?.token) unused(new)
                throw NotStored(e)
            }
            storedKey = new.key
            access = accessOf(new).also { now -> current.value = open(now).also { it.syncSoon() } }
            if (new.refresh.isNotEmpty()) welcomed.value = new
            // Only now that the new account is stored for sure.
            folders.listFiles { file -> file.name != new.key }?.forEach { it.deleteRecursively() }
            if (old != null && old.account.token != new.token) scope.launch { revoke(old.account) }
        }
        BackgroundSync.schedule(context)
        // Changes that waited for this sign-in; the run that would have sent them has given up.
        repository()?.let {
            it.load()
            if (it.state.value.pending > 0) BackgroundSync.sendLater(context, undoMs())
        }
        Unit
    }

    fun switchAccount() {
        val to = asking.value ?: return
        scope.launch { runCatching { start(to.account, to.key, discard = true) }.onFailure { log("Account not switched", it) } }
    }

    fun keepAccount() {
        val unused = asking.value?.account ?: return
        asking.value = null
        unused(unused)
    }

    /** Nobody signs in with [account] after all. */
    fun unused(account: Account) {
        scope.launch { revoke(account) }
    }

    fun setTitleInNotification(on: Boolean) {
        settings.update { it.copy(titleInNotification = on) }
        val repo = repository.value ?: return
        scope.launch {
            FocusAlarm.update(context, repo)
            ReminderAlarm.update(context, repo)
        }
    }

    fun setReminders(on: Boolean) {
        settings.update { it.copy(reminders = on) }
        val repo = repository.value ?: return
        scope.launch {
            // What was due in the meantime is not made up for.
            if (on) repo.saved { repo.remindFromNow() }
            ReminderAlarm.update(context, repo)
        }
    }

    fun setBackgroundSync(on: Boolean, minutes: Int = settings.flow.value.syncMinutes) {
        settings.update { it.copy(backgroundSync = on, syncMinutes = minutes) }
        scope.launch { BackgroundSync.schedule(context) }
    }

    /** Signs out, on the server too if it can be reached; what was not sent is lost. */
    suspend fun signOut() = withContext(NonCancellable + Dispatchers.IO) {
        val old = lock.withLock {
            val old = account
            accountScope?.cancel()
            current.value = null
            access = null
            accounts.clear()
            store?.close()
            store = null
            storedKey = null
            folders.deleteRecursively()
            old
        }
        BackgroundSync.cancel(context)
        FocusAlarm.cancel(context)
        ReminderAlarm.cancel(context)
        Surfaces.update(context)
        if (old != null) revoke(old)
    }

    /** Ends access that was given to this watch; a token the user typed in belongs to the user. */
    private suspend fun revoke(account: Account) {
        if (account.tokenId.isEmpty()) return
        withTimeoutOrNull(10_000) {
            try {
                if (account.refresh.isNotEmpty()) signOutDevice(account.server, account.refresh)
                else Api(account.server, account.token).deleteToken(account.tokenId)
                accounts.forgetSpare(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Token not removed", e)
                // It no longer works; otherwise the next start tries again if it was never in use.
                if (e is ApiError && (e.signedOut || e.status == 404)) accounts.forgetSpare(account)
            }
        }
    }

    companion object {
        @Volatile private var instance: Session? = null
        fun get(context: Context): Session =
            instance ?: synchronized(this) { instance ?: Session(context.applicationContext).also { instance = it } }
    }
}
