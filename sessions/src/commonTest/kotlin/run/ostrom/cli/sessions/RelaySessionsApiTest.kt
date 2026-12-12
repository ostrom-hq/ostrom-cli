// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import run.ostrom.cli.platform.LoopbackHttp
import run.ostrom.cli.platform.LoopbackRequest
import run.ostrom.cli.platform.LoopbackResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the session tools read of Ostrom's answers: what the contract says, or an `unreadable` refusal. */
class RelaySessionsApiTest {
    private fun api(status: Int = 200, body: String) = RelaySessionsApi(
        object : LoopbackHttp {
            override fun exchange(port: Int, request: LoopbackRequest, timeoutMillis: Int) =
                Result.success(LoopbackResponse(status, body))
        },
        1,
        "t",
    )

    private fun unreadable(call: () -> Unit) =
        assertEquals(RelaySessionsApi.UNREADABLE, assertFailsWith<SessionsApiException> { call() }.code)

    @Test
    fun anAnswerOutsideTheContractIsUnreadable() {
        val entry = """{"id":"s1","name":"n","ownerId":"m1","createdAt":"2027-01-15T08:00:00Z"}"""
        for (field in listOf("id", "name", "ownerId", "createdAt")) {
            val without = entry.replace(""""$field":""", """"other$field":""")
            unreadable { api(body = """{"items":[$without]}""").directory(null, null, 1) }
        }
        for (body in listOf("""{"items":{}}""", """{"items":[1]}""", "not json", "[]")) {
            unreadable { api(body = body).directory(null, null, 1) }
            unreadable { api(body = body).devices() }
        }
        assertEquals("s1", api(body = """{"items":[$entry]}""").directory(null, null, 1).items.single().id)
    }

    @Test
    fun anInboxWithoutMessagesIsEmptyAndAnInformationalAnswerIsARefusal() {
        assertEquals(emptyList(), api(body = """{"open":false}""").inbox())
        assertEquals("http_103", assertFailsWith<SessionsApiException> { api(103, "{}").inbox() }.code)
    }

    /** A directory of [size] sessions named `n<i>`, in pages that always say where the next one starts. */
    private class Directory(private val size: Int, private val most: Int = Int.MAX_VALUE) : SessionsApi {
        override fun directory(owner: String?, before: String?, limit: Int): DirectoryPage {
            val start = before?.removePrefix("s")?.toInt()?.plus(1) ?: 0
            val items = (start until minOf(start + minOf(limit, most), size)).map {
                DirectoryEntry("s$it", "n$it", "m1", null, "2027-01-15T08:00:00Z")
            }
            return DirectoryPage(items, items.lastOrNull()?.id?.takeIf { start + limit < size })
        }
        override fun send(session: String, request: JsonObject) = error("unused")
        override fun devices() = error("unused")
        override fun start(request: JsonObject, idempotencyKey: String) = error("unused")
        override fun inbox() = error("unused")
    }

    @Test
    fun aQueryReadsUntilItsLimitTheEndOrItsLastPage() {
        val endless = Directory(1_000)
        val none = DirectoryRead.of(endless, null, null, 5, listOf("nothing"))
        assertEquals(DirectoryRead.MAX_PAGES, none.pages)
        assertEquals("s249", none.cursor)
        val short = DirectoryRead.of(Directory(60), null, null, 5, listOf("nothing"))
        assertEquals(2 to null, short.pages to short.cursor)
        val found = DirectoryRead.of(Directory(1_000), null, null, 2, listOf("n7"))
        assertEquals(listOf("s7", "s70"), found.found.map { it.id })
        assertEquals("s70", found.cursor)
        val plain = DirectoryRead.of(Directory(3), null, null, 5, null)
        assertEquals(1 to 3, plain.pages to plain.found.size)
        val sparse = DirectoryRead.of(Directory(10, most = 1), null, null, 5, null)
        assertEquals(1 to "s0", sparse.pages to sparse.cursor, "without a query, one page however short")
    }

    @Test
    fun aNumberIsAWholeNumberOnly() {
        val body = JsonObject(
            mapOf(
                "i" to JsonPrimitive(3),
                "d" to JsonPrimitive(1.5),
                "s" to JsonPrimitive("3"),
                "o" to JsonObject(emptyMap()),
            ),
        )
        assertEquals(3, body.number("i"))
        for (name in listOf("d", "s", "o", "absent")) assertNull(body.number(name), name)
    }

    @Test
    fun aFieldIsReadOnlyAsItsType() {
        val body = JsonObject(mapOf("s" to JsonPrimitive("x"), "n" to JsonPrimitive(1), "t" to JsonPrimitive(true)))
        assertEquals("x", body.text("s"))
        assertNull(body.text("n"))
        assertNull(body.text("o"))
        assertTrue(body["t"].isTrue())
        assertFalse(JsonPrimitive("true").isTrue())
        assertFalse(JsonNull.isTrue())
        assertFalse(null.isTrue())
        assertFalse(body["n"].isTrue())
    }
}
