package de.mcdax.opentodowear

/** Asks what the page would ask. [name] is what the page makes up for one conversation. */
internal class FakePhone(key: ByteArray, sid: String, private val name: String = "one") {
    private val envelopes = Envelopes(key, sid)

    fun question(round: Int, request: PageRequest = PageRequest()): ByteArray =
        envelopes.question(round, AppJson.encodeToString(PageRequest.serializer(), request.copy(phone = name)).encodeToByteArray())

    fun read(round: Int, envelope: ByteArray): PageAnswer = AppJson.decodeFromString(envelopes.openAnswer(round, envelope).decodeToString())
}
