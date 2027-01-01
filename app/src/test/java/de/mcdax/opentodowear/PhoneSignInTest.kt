package de.mcdax.opentodowear

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress

/** What the phone's questions lead to, against a server that plays OpenTodo. */
class PhoneSignInTest {
    private var secondFactor = false
    private var encrypted = false
    private var tokenId = true
    private val calls = ArrayList<String>()
    private val bodies = ArrayList<String>()
    private val accountKey = ByteArray(32) { it.toByte() }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/v1/") { x ->
            val path = x.requestURI.path.removePrefix("/api/v1/")
            val body = x.requestBody.readBytes().decodeToString()
            fun sent(name: String) = AppJson.parseToJsonElement(body).jsonObject.text(name)
            calls += "${x.requestMethod} $path"
            bodies += body
            val (status, answer) = when (path) {
                "auth/login" -> when {
                    sent("password") != "secret" -> 401 to error("invalid_credentials")
                    secondFactor -> 200 to """{"mfaRequired":true,"challenge":"c"}"""
                    else -> 200 to "{}"
                }
                "auth/mfa" -> if (sent("code") == "123456") 200 to "{}" else 401 to error("mfa_code_invalid")
                "tokens" -> 201 to if (tokenId) """{"secret":"otd_new","token":{"id":"t1"}}""" else """{"secret":"otd_new"}"""
                "me" -> if (x.requestHeaders.getFirst("Authorization") == "Bearer wrong") 401 to error("unauthorized")
                else 200 to """{"user":{"id":"u1","name":"Anna"},"auth":{"scope":"full"},"encryption":{"enabled":$encrypted}}"""
                "encryption/keys" -> 200 to """{"keys":${AppJson.encodeToString(KeySet.serializer(), keySet(accountKey, "grüne Äpfel", 5))}}"""
                else -> 200 to "{}"
            }
            if (path.startsWith("auth/") && status == 200) x.responseHeaders.add("Set-Cookie", "opentodo_session=s; Path=/; HttpOnly")
            x.responseHeaders.add("Content-Type", "application/json")
            val bytes = answer.encodeToByteArray()
            x.sendResponseHeaders(status, bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val address = "http://127.0.0.1:${server.address.port}"

    private fun error(code: String) = """{"error":{"code":"$code","message":""}}"""

    @After
    fun stop() = server.stop(0)

    private val confirmed = ArrayList<Who>()
    private var confirms = true
    private val unused = ArrayList<Account>()
    private val finished = ArrayList<Pair<Account, AccountKey?>>()
    private var questionLeft = false

    private val created = ArrayList<Account>()
    private var valid = true

    private fun signIn(unlock: Account? = null) = PageSignIn(
        CoroutineScope(Dispatchers.Default), { it.name }, unlock, confirm = { confirmed += it; confirms }, valid = { valid }, onCreated = { created += it }, onUnused = { unused += it },
        finish = { account, key -> finished += account to key; questionLeft },
    )

    private fun password(password: String = "secret") = PageRequest(server = address, email = " a@b.example ", password = password)

    @Test
    fun `a password is enough where nothing else is asked for`() = runBlocking {
        assertEquals(PageAnswer("done"), signIn().answer(password()))
        assertEquals("a@b.example" to "otd_new", finished.single().first.run { email to token })
        assertNull(finished.single().second)
        assertEquals(listOf("otd_new"), created.map { it.token })
        assertEquals(listOf(Who("a@b.example", address)), confirmed)
        assertTrue(unused.isEmpty())
    }

    @Test
    fun `a wrong password can be corrected without being asked on the watch again`() = runBlocking {
        val steps = signIn()
        assertEquals(PageAnswer("error", "CREDENTIALS"), steps.answer(password("wrong")))
        assertEquals(PageAnswer("done"), steps.answer(password()))
        assertEquals(1, confirmed.size)
        // Somebody else is a new question.
        val other = signIn()
        other.answer(password("wrong"))
        other.answer(password("wrong").copy(email = "c@d.example"))
        assertEquals(listOf("a@b.example", "a@b.example", "c@d.example"), confirmed.map { it.name })
    }

    @Test
    fun `nothing reaches the server before the watch has said yes`() = runBlocking {
        confirms = false
        assertEquals(PageAnswer("denied"), signIn().answer(password()))
        assertTrue("$calls", calls.isEmpty())
        assertTrue(finished.isEmpty())
    }

    @Test
    fun `an address that cannot be used is no question for the watch`() = runBlocking {
        assertEquals(PageAnswer("error", "INSECURE"), signIn().answer(password().copy(server = "http://todo.example")))
        assertEquals(PageAnswer("error", "ADDRESS"), signIn().answer(password().copy(server = "")))
        assertTrue(confirmed.isEmpty())
    }

    @Test
    fun `asks for the second factor until it is right`() = runBlocking {
        secondFactor = true
        val steps = signIn()
        assertEquals(PageAnswer("code"), steps.answer(password()))
        assertEquals(PageAnswer("code", "CODE"), steps.answer(PageRequest(code = "000000")))
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(code = "123 456")))
        assertEquals(1, finished.size)
        assertEquals(1, confirmed.size)
    }

    @Test
    fun `asks for the passphrase of an encrypted account until it is right`() = runBlocking {
        encrypted = true
        val steps = signIn()
        assertEquals(PageAnswer("passphrase"), steps.answer(password()))
        assertEquals(PageAnswer("passphrase", "PASSPHRASE"), steps.answer(PageRequest(passphrase = "grüne Birnen")))
        assertTrue(finished.isEmpty())
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(passphrase = "grüne Äpfel")))
        assertArrayEquals(accountKey, finished.single().second!!.bytes)
        steps.close()
        assertTrue("the account is in use", unused.isEmpty())
        assertTrue("the server never sees the passphrase", bodies.none { "grüne" in it })
    }

    @Test
    fun `the passphrase can wait`() = runBlocking {
        encrypted = true
        val steps = signIn()
        steps.answer(password())
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(skip = true)))
        assertNull(finished.single().second)
    }

    @Test
    fun `an account nobody finished is reported, so that its access can be ended`() = runBlocking {
        encrypted = true
        val steps = signIn()
        steps.answer(password())
        steps.close()
        steps.close()
        assertEquals(listOf("otd_new"), unused.map { it.token })
        assertTrue(finished.isEmpty())
    }

    @Test
    fun `signs in with a token, which reaches the server only after the watch has said yes`() = runBlocking {
        confirms = false
        assertEquals(PageAnswer("denied"), signIn().answer(PageRequest(server = address, token = "otd_mine")))
        assertTrue("$calls", calls.isEmpty())
        confirms = true
        confirmed.clear()
        val steps = signIn()
        assertEquals(PageAnswer("error", "TOKEN"), steps.answer(PageRequest(server = address, token = "wrong")))
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(server = address, token = "otd_mine")))
        assertEquals("a mistyped one does not ask again", listOf(Who(null, address)), confirmed)
        assertEquals("Anna" to "otd_mine", finished.single().first.run { email to token })
    }

    @Test
    fun `a code that has become too old signs nobody in`() = runBlocking {
        valid = false
        val steps = signIn()
        assertThrows(CancellationException::class.java) { runBlocking { steps.answer(password()) } }
        steps.close()
        assertTrue(finished.isEmpty())
        assertEquals("its access can be ended", listOf("otd_new"), unused.map { it.token })
    }

    @Test
    fun `new access is known before anything else can go wrong`() = runBlocking {
        val seen = ArrayList<Pair<Account, Int>>()
        val done = signIn(address, "a@b.example", "secret") { seen += it to calls.count { it == "GET me" } } as SignInStep.Done
        assertEquals("otd_new" to "t1", seen.single().first.run { token to tokenId })
        assertEquals(0, seen.single().second)
        assertEquals("otd_new", done.account.token)
        calls.clear()
        assertThrows(NotStored::class.java) { runBlocking { signIn(address, "a@b.example", "secret") { throw IOException("no space left") } } }
        assertTrue("$calls", "DELETE tokens/t1" in calls && "GET me" !in calls)
    }

    @Test
    fun `access that nobody could end again is not used`() = runBlocking {
        tokenId = false
        var seen = false
        assertThrows(NotOpenTodo::class.java) { runBlocking { signIn(address, "a@b.example", "secret") { seen = true } } }
        assertFalse(seen)
        assertTrue("$calls", "GET me" !in calls)
    }

    @Test
    fun `new access is written down on another thread than that of the screen`() = runBlocking {
        val here = Thread.currentThread()
        var there: Thread? = null
        signIn(address, "a@b.example", "secret") { there = Thread.currentThread() }
        assertNotNull(there)
        assertNotSame(here, there)
    }

    @Test
    fun `only unlocks an account that is signed in`() = runBlocking {
        val account = Account(serverAddress(address).getOrThrow(), "a@b.example", "otd_old", "t0", "u1")
        val steps = signIn(unlock = account)
        // Whoever has the code cannot put another account in its place.
        assertEquals(PageAnswer("passphrase"), steps.answer(password()))
        assertEquals(PageAnswer("passphrase"), steps.answer(PageRequest(skip = true)))
        assertTrue("$calls", calls.isEmpty())
        assertEquals(PageAnswer("passphrase", "PASSPHRASE"), steps.answer(PageRequest(passphrase = "x")))
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(passphrase = "grüne Äpfel")))
        assertEquals("otd_old" to 5L, finished.single().run { first.token to second?.since })
        steps.close()
        assertTrue("it stays signed in", unused.isEmpty())
    }

    @Test
    fun `says when the watch has a question left`() = runBlocking {
        questionLeft = true
        assertEquals(PageAnswer("watch"), signIn().answer(password()))
    }
}
