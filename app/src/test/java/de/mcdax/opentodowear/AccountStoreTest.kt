package de.mcdax.opentodowear

import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import kotlin.concurrent.thread

class AccountStoreTest {
    private val prefs = FakePrefs()
    private var destroyed = false
    private var unreadable: Exception? = null
    private var onEncrypt = {}
    private val safe = object : Safe {
        override fun encrypt(plain: String) = plain.reversed().also { onEncrypt() }
        override fun decrypt(stored: String) = unreadable?.let { throw it } ?: stored.reversed()
        override fun destroy() { destroyed = true }
    }
    private val store = AccountStore(prefs, safe)
    private val anna = Account("https://todo.example/".toHttpUrl(), "a@b.example", "otd_a", "t1", "u1")
    private val ben = anna.copy(email = "b@b.example", token = "otd_b", tokenId = "t2", userId = "u2")
    private val key = AccountKey(ByteArray(32) { 1 }, 5)

    private fun full(block: () -> Unit) {
        prefs.full = true
        assertThrows(IOException::class.java) { block() }
        prefs.full = false
    }

    @Test
    fun `keeps an account with its key`() {
        store.save(anna, key)
        assertEquals(anna, store.load())
        assertArrayEquals(key.bytes, store.keyStorage(anna).loadKey()?.bytes)
        store.save(anna.copy(token = "otd_c"))
        assertArrayEquals("the same account", key.bytes, store.keyStorage(anna).loadKey()?.bytes)
        store.save(ben)
        assertEquals(ben, store.load())
        assertNull(store.keyStorage(anna).loadKey())
        assertNull(store.keyStorage(ben).loadKey())
    }

    @Test
    fun `an account that cannot be stored leaves the one before as it was`() {
        full { store.save(anna, key) }
        assertNull(store.load())
        assertTrue(prefs.all.isEmpty())
        store.save(anna, key)
        full { store.save(ben) }
        assertEquals(anna, store.load())
        assertArrayEquals(key.bytes, store.keyStorage(anna).loadKey()?.bytes)
        full { store.save(ben, AccountKey(ByteArray(32) { 2 }, 6)) }
        assertArrayEquals(key.bytes, store.keyStorage(anna).loadKey()?.bytes)
        full { store.keyStorage(anna).saveKey(null) }
        assertArrayEquals(key.bytes, store.keyStorage(anna).loadKey()?.bytes)
    }

    @Test
    fun `access that is not in use yet is remembered until it is taken over or ended`() {
        store.keepSpare(anna)
        store.keepSpare(ben)
        assertTrue("unreadable for others", prefs.all.values.none { "otd_" in it.toString() })
        assertNull("nobody is signed in by that", store.load())
        assertEquals(setOf("t1" to "otd_a", "t2" to "otd_b"), store.spares().map { it.tokenId to it.token }.toSet())
        assertEquals(anna.server, store.spares().first().server)
        store.save(anna)
        assertEquals(listOf("t2"), store.spares().map { it.tokenId })
        store.clear()
        assertNull(store.load())
        assertEquals("still to be ended", listOf("t2"), store.spares().map { it.tokenId })
        store.forgetSpare(ben)
        assertTrue(store.spares().isEmpty())
        full { store.keepSpare(ben) }
        assertTrue(store.spares().isEmpty())
    }

    @Test
    fun `access that can only not be read at the moment is still ended later`() {
        store.keepSpare(anna)
        for (e in listOf(ProviderException("busy"), IllegalStateException())) {
            unreadable = e
            assertTrue(store.spares().isEmpty())
        }
        unreadable = null
        assertEquals(listOf("otd_a"), store.spares().map { it.token })
        unreadable = AEADBadTagException()
        assertTrue(store.spares().isEmpty())
        assertTrue("nobody can ever read it", prefs.all.isEmpty())
    }

    @Test
    fun `whoever stores a key does so alone`() {
        store.save(anna)
        // Between looking who is signed in and writing the key, somebody else signs in.
        var other: Thread? = null
        onEncrypt = {
            onEncrypt = {}
            other = thread { store.save(ben) }.also { it.join(300) }
        }
        store.keyStorage(anna).saveKey(key)
        other!!.join()
        assertEquals(ben, store.load())
        assertNull("the key of somebody else", prefs.all["vault"])
    }

    @Test
    fun `a token is of no use after signing out, even if nothing can be written`() {
        store.save(anna)
        val device = store.device
        store.clear()
        assertEquals(setOf("device"), prefs.all.keys)
        assertEquals(device, store.device)
        assertTrue(!destroyed)
        store.save(anna)
        prefs.full = true
        store.clear()
        assertTrue(destroyed)
    }
}

/** Like those of Android: a commit that fails has changed the values in memory all the same. */
private class FakePrefs : SharedPreferences {
    private val values = HashMap<String, Any?>()
    var full = false

    override fun getAll(): Map<String, *> = HashMap(values)
    override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?) = throw UnsupportedOperationException()
    override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit() = object : SharedPreferences.Editor {
        private val changes = ArrayList<() -> Unit>()
        private fun put(key: String, value: Any?) = apply { changes += { values[key] = value } }
        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, values: Set<String>?) = put(key, values)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = apply { changes += { values.remove(key) } }
        override fun clear() = apply { changes += values::clear }
        override fun commit(): Boolean { changes.forEach { it() }; return !full }
        override fun apply() { commit() }
    }
}
