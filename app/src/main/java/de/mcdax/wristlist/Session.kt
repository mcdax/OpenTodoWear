package de.mcdax.wristlist

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The account on this watch and its data; one per process, shared by the app, tiles, complications and background sync. */
class Session private constructor(val context: Context) {
    val accounts = AccountStore(context)
    val settings = SettingsStore.get(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var accountScope: CoroutineScope? = null
    private var store = FileStore(context.filesDir)

    private val mutable = MutableStateFlow(accounts.load()?.let(::open))

    init {
        // Goals and accent colour are shown outside the app too.
        scope.launch { settings.flow.drop(1).collect { Surfaces.update(context) } }
    }

    /** Null while nobody is signed in. */
    val repository: StateFlow<Repository?> = mutable
    var account: Account? = accounts.load()
        private set

    private fun open(account: Account): Repository {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        accountScope = scope
        store = FileStore(context.filesDir)
        val repo = Repository(store, Api(account.server, account.token), accounts.device, scope)
        // Tiles and complications show numbers from the lists; only ask the system to redraw when one of them changed.
        scope.launch {
            repo.state.filter { it.loaded }.map { Surfaces.content(repo) }.distinctUntilChanged().collect { Surfaces.update(context) }
        }
        return repo
    }

    /** After signing in. The same account keeps what is stored and not sent yet, any other starts empty. */
    fun start(account: Account) {
        val same = accounts.lastServer == account.server.toString() && accounts.lastEmail == account.email
        accountScope?.cancel()
        store.close()
        if (!same) store.clear()
        accounts.save(account)
        this.account = account
        mutable.value = open(account)
        BackgroundSync.schedule(context)
    }

    fun setBackgroundSync(on: Boolean) {
        settings.update { it.copy(backgroundSync = on) }
        BackgroundSync.schedule(context)
    }

    /** Signs out, on the server too if it can be reached; what was not sent is lost. */
    suspend fun signOut() {
        val old = account
        val tokenId = old?.tokenId.orEmpty()
        accountScope?.cancel()
        mutable.value = null
        account = null
        accounts.clear()
        store.close()
        store.clear()
        BackgroundSync.cancel(context)
        Surfaces.update(context)
        if (old != null && tokenId.isNotEmpty()) {
            withTimeoutOrNull(10_000) {
                runCatching { Api(old.server, old.token).deleteToken(tokenId) }.onFailure { log("Token not removed", it) }
            }
        }
    }

    companion object {
        @Volatile private var instance: Session? = null
        fun get(context: Context): Session =
            instance ?: synchronized(this) { instance ?: Session(context.applicationContext).also { instance = it } }
    }
}
