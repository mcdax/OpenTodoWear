package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The vectors in `src/test/resources` come from OpenTodo's repository (AGPL-3.0). */
internal fun vectors(file: String): JsonObject =
    AppJson.parseToJsonElement(CryptoTest::class.java.getResource("/$file")!!.readText()).jsonObject

internal fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class CryptoTest {
    private val all = vectors("e2ee.vectors.json")
    private fun list(name: String) = (all[name] as JsonArray).map { it.jsonObject }
    private fun JsonObject.open() = Vault(hex(text("key")!!)).open(text("entity")!!, text("entityId")!!, text("field")!!, text("value")!!)

    @Test
    fun `opens and seals like OpenTodo`() {
        for (v in list("content")) {
            assertEquals(v.text("plaintext"), v.open())
            val vault = Vault(hex(v.text("key")!!))
            assertEquals(v.text("value"), vault.seal(v.text("entity")!!, v.text("entityId")!!, v.text("field")!!, v.text("plaintext")!!, hex(v.text("nonce")!!)))
        }
        for (v in list("contentV2")) assertEquals(v.text("plaintext"), v.open())
    }

    @Test
    fun `refuses what was changed on the way`() {
        // Whether a text is as old as it says can only be told from the change log, which the watch does not read for texts.
        val forged = list("refusedV2").filter { it.text("reason") == "decrypt" }
        assertTrue(forged.isNotEmpty())
        for (v in forged) assertNull(v.text("name"), v.open())
    }

    @Test
    fun `a text only opens where it belongs`() {
        val vault = Vault(ByteArray(32) { it.toByte() })
        val value = vault.seal("task", "a", "title", "Dentist")
        assertTrue(sealed(value))
        assertEquals("Dentist", vault.open("task", "a", "title", value))
        assertNull(vault.open("task", "b", "title", value))
        assertNull(vault.open("task", "a", "description", value))
        assertNull(vault.open("project", "a", "title", value))
        assertNull(Vault(ByteArray(32)).open("task", "a", "title", value))
        assertNotEquals("the same text must not look the same twice", value, vault.seal("task", "a", "title", "Dentist"))
    }

    @Test
    fun `leaves plain and empty texts alone`() {
        val vault = Vault(ByteArray(32))
        assertEquals("", vault.seal("task", "a", "title", ""))
        for (text in listOf("", "Dentist", "enc: milk", "enc:v1:short")) {
            assertFalse(sealed(text))
            assertEquals(text, vault.open("task", "a", "title", text))
        }
        // Written by a version that does not exist yet.
        assertNull(vault.open("task", "a", "title", vault.seal("task", "a", "title", "x").replace("v1", "v9").padEnd(60, 'A')))
    }

    @Test
    fun `a passphrase opens the key of the account`() {
        val v = all["passphrase"]!!.jsonObject
        val wrapped = fromBase64(v.text("wrapped")!!)!!
        val salt = hex(v.text("salt")!!)
        val kek = passphraseKey(v.text("passphrase")!!, salt, v.text("iterations")!!.toInt())
        assertArrayEquals(hex(v.text("accountKey")!!), unwrap(kek, wrapped))
        assertNull(unwrap(passphraseKey("correct horse battery stapl", salt, 1000), wrapped))
        assertArrayEquals("é typed as one or as two characters", passphraseKey("café", salt, 1000), passphraseKey("café", salt, 1000))
    }

    @Test
    fun `does not touch key sets that are too weak or unknown`() {
        val v = all["passphrase"]!!.jsonObject
        val keys = KeySet(1, 1, toBase64(hex(v.text("salt")!!)), 600_000, v.text("wrapped")!!)
        fun refused(keys: KeySet) = runCatching { unlock(keys, "correct horse battery staple") }.exceptionOrNull() is UnusableKeySet
        assertTrue(refused(keys.copy(iterations = 1000)))
        assertTrue(refused(keys.copy(iterations = Int.MAX_VALUE)))
        assertTrue(refused(keys.copy(kdf = 2)))
        assertTrue(refused(keys.copy(salt = "")))
        assertTrue(refused(keys.copy(wrappedByPassphrase = "%")))
        // Wrapped with 1000 iterations, so this is a wrong passphrase for it.
        assertTrue(runCatching { unlock(keys, "correct horse battery staple") }.exceptionOrNull() is WrongPassphrase)
    }
}
