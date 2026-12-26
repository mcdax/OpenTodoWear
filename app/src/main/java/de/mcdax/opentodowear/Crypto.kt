package de.mcdax.opentodowear

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/*
 * End-to-end encryption as OpenTodo does it (docs/e2ee.md there): texts are sealed one by one with the account's key,
 * and the server only stores that key wrapped with the passphrase. The watch unwraps it once and never sends it or the
 * passphrase anywhere.
 */

/** What the server keeps so that a device can get at the account's key. Binary values are base64url. */
@Serializable
data class KeySet(
    val version: Int = 0,
    /** 1: PBKDF2 with HMAC-SHA-256. */
    val kdf: Int = 0,
    val salt: String = "",
    val iterations: Int = 0,
    val wrappedByPassphrase: String = "",
    /** Stays the same when the passphrase is changed; encrypted anew, the account has another key and another date. */
    val createdAt: Long = 0,
)

/** The passphrase does not fit the key set. */
class WrongPassphrase : Exception("wrong passphrase")

/** A key set this version must not or cannot use. */
class UnusableKeySet(message: String) : Exception(message)

/** Fewer would make guessing the passphrase cheap for whoever has the key set; more would keep the watch busy for minutes. */
private val ITERATIONS = 600_000..10_000_000

private const val KEY_BYTES = 32
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
private const val STAMP_BYTES = 8

/** The account's key. Takes a second or more on a watch: not for the main thread. */
internal fun unlock(keys: KeySet, passphrase: String): ByteArray {
    // Also keeps a server from talking the watch into a wrapping that is easy to break.
    if (keys.kdf != 1) throw UnusableKeySet("kdf ${keys.kdf}")
    if (keys.iterations !in ITERATIONS) throw UnusableKeySet("${keys.iterations} iterations")
    val salt = fromBase64(keys.salt)?.takeIf { it.size >= 16 } ?: throw UnusableKeySet("salt")
    val wrapped = fromBase64(keys.wrappedByPassphrase)?.takeIf { it.size == KEY_BYTES + 8 } ?: throw UnusableKeySet("wrapped key")
    return unwrap(passphraseKey(passphrase, salt, keys.iterations), wrapped) ?: throw WrongPassphrase()
}

internal fun passphraseKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
    // The same letters can be typed in two ways (é as one character or as e and an accent).
    val text = Normalizer.normalize(passphrase, Normalizer.Form.NFC)
    if (text.isEmpty()) throw WrongPassphrase()
    val spec = PBEKeySpec(text.toCharArray(), salt, iterations, KEY_BYTES * 8)
    try {
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
        spec.clearPassword()
    }
}

/** AES key unwrap (RFC 3394); null if [kek] is not the key it was wrapped with. */
internal fun unwrap(kek: ByteArray, wrapped: ByteArray): ByteArray? {
    if (wrapped.size < 24 || wrapped.size % 8 != 0) return null
    val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES")) }
    val n = wrapped.size / 8 - 1
    val out = wrapped.copyOf()
    val block = ByteArray(16)
    for (j in 5 downTo 0) for (i in n downTo 1) {
        val t = (n * j + i).toLong()
        val a = ByteBuffer.wrap(out).getLong(0) xor t
        ByteBuffer.wrap(block).putLong(a).put(out, i * 8, 8)
        aes.doFinal(block).let { clear ->
            clear.copyInto(out, 0, 0, 8)
            clear.copyInto(out, i * 8, 8, 16)
        }
    }
    var wrong = 0
    for (i in 0 until 8) wrong = wrong or (out[i].toInt() xor 0xA6)
    return if (wrong and 0xff == 0) out.copyOfRange(8, out.size) else null
}

/** A sealed text; a title somebody typed as "enc: milk" is none. */
private val SEALED = Regex("enc:v[0-9]+:[A-Za-z0-9_-]{38,}")

internal fun sealed(value: String): Boolean = value.startsWith("enc:v") && SEALED.matches(value)

/** The longest text OpenTodo takes in one field of an encrypted account. */
internal const val MAX_SEALED_BYTES = 48_000

/**
 * Seals and opens the texts of one account. Where a text belongs is part of the seal, so the server cannot pass off the
 * text of one task as that of another.
 */
class Vault(key: ByteArray, private val random: SecureRandom = SecureRandom()) {
    private val key = SecretKeySpec(key, "AES")

    /** Empty texts stay as they are, as in OpenTodo's own apps. */
    fun seal(entity: String, id: String, field: String, text: String): String =
        if (text.isEmpty()) text else seal(entity, id, field, text, ByteArray(NONCE_BYTES).also(random::nextBytes))

    internal fun seal(entity: String, id: String, field: String, text: String, nonce: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD("$entity\u0000$id\u0000$field".toByteArray())
        return "enc:v1:" + toBase64(nonce + cipher.doFinal(text.toByteArray()))
    }

    /** The text in [value], [value] itself if it is not sealed, or null if this key does not open it. */
    fun open(entity: String, id: String, field: String, value: String): String? {
        if (!sealed(value)) return value
        val version = value.substring(5).substringBefore(':')
        val data = fromBase64(value.substringAfterLast(':')) ?: return null
        val name = "$entity\u0000$id\u0000$field"
        return when (version) {
            "1" -> open(data, 0, name.toByteArray())
            // The second format also says when the text was written.
            "2" -> if (data.size < STAMP_BYTES) null
            else open(data, STAMP_BYTES, "opentodo/e2ee/v2\u0000$name\u0000".toByteArray() + data.copyOf(STAMP_BYTES))
            else -> null
        }
    }

    private fun open(data: ByteArray, from: Int, about: ByteArray): String? {
        if (data.size < from + NONCE_BYTES + TAG_BYTES) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, data, from, NONCE_BYTES))
            cipher.updateAAD(about)
            String(cipher.doFinal(data, from + NONCE_BYTES, data.size - from - NONCE_BYTES))
        } catch (_: GeneralSecurityException) {
            null
        }
    }
}

internal fun toBase64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun fromBase64(text: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(text)
} catch (_: IllegalArgumentException) {
    null
}
