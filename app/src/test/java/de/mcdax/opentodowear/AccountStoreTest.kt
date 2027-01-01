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
    fun `an account of an earlier version stays signed in with its token`() {
        // As version 0.5.0 has written it.
        prefs.edit().putString("server", "https://todo.example/").putString("email", "a@b.example").putString("token", "otd_a".reversed())
            .putString("tokenId", "t1").putString("userId", "u1").putString("spare.t2", "https://todo.example/\notd_b".reversed()).commit()
        assertEquals(anna, store.load())
        assertEquals("", store.load()!!.refresh)
        assertEquals(listOf("otd_b" to ""), store.spares().map { it.token to it.refresh })
    }

    @Test
    fun `the access of a device is stored with what renews it`() {
        val device = anna.copy(token = "a1", tokenId = "device-1", refresh = "r1", expiresAt = 1_234)
        store.keepSpare(device)
        assertEquals(listOf("a1" to "r1"), store.spares().map { it.token to it.refresh })
        store.save(device, key)
        assertEquals(device, store.load())
        assertTrue(store.spares().isEmpty())
        assertTrue("unreadable for others", prefs.all.values.none { it == "a1" || it == "r1" })
        val renewed = device.copy(token = "a2", refresh = "r2", expiresAt = 5_678)
        full { store.renewed(renewed) }
        assertEquals(device, store.load())
        store.renewed(renewed)
        assertEquals(renewed, store.load())
        assertArrayEquals(key.bytes, store.keyStorage(device).loadKey()?.bytes)
        store.save(anna)
        assertEquals("nothing left of the device", anna, store.load())
    }

    @Test
    fun `access that was renewed while signing out does not come back`() {
        val device = anna.copy(tokenId = "device-1", refresh = "r1", expiresAt = 1)
        store.save(device)
        store.clear()
        store.renewed(device.copy(refresh = "r2"))
        assertNull(store.load())
        store.save(ben)
        store.renewed(device.copy(refresh = "r2"))
        assertEquals(ben, store.load())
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
