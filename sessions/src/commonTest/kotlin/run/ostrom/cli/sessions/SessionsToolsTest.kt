// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import run.ostrom.cli.platform.LoopbackException
import run.ostrom.cli.platform.LoopbackFailure
import run.ostrom.cli.platform.LoopbackHttp
import run.ostrom.cli.platform.LoopbackRequest
import run.ostrom.cli.platform.LoopbackResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `ostrom-sessions` tools against a fake Ostrom behind the relay (TeamCode's `SessionsMcpServerTest`). */
class SessionsToolsTest {
    private val session = "00000000-0000-4000-8000-0000000000cc"
    private val other = "00000000-0000-4000-8000-0000000000dd"

    private fun entry(id: String, name: String, owner: String = "m2") =
        DirectoryEntry(id, name, owner, "user${owner.removePrefix("m")}", "2027-01-15T08:00:00Z")

    /** The routes as Ostrom answers them through the relay, recording each request. */
    private inner class Server(
        starts: Boolean = true,
        inbox: Boolean = false,
        agent: String? = "claude",
    ) : LoopbackHttp {
        val requests = mutableListOf<LoopbackRequest>()

        /** The directory, newest first, served in pages of the asked size. */
        var directory = listOf(entry(session, "Fix the login", "m1"), entry(other, "Ship the API"))
        var startAnswer = 202 to """{"waitId":"w-1","status":"awaiting_approval"}"""
        var refusal: Pair<Int, String>? = null
        var down = false
        var mail = emptyList<String>()
        var keys = 0
        val tools = SessionsTools(
            RelaySessionsApi(this, 4100, "cap"),
            SessionsOptions(session, starts, inbox, agent),
        ) { "key-${++keys}" }
        val dispatcher = tools.dispatcher("1.0.0")

        override fun exchange(port: Int, request: LoopbackRequest, timeoutMillis: Int): Result<LoopbackResponse> {
            requests += request
            assertEquals(4100, port)
            assertEquals("Bearer cap", request.headers["Authorization"])
            val path = request.path.substringBefore('?')
            val (status, body) = refusal ?: when ("${request.method} $path") {
                "GET /api/v1/cloud/sessions" -> 200 to page(query(request.path))
                "POST /api/v1/cloud/sessions/$other/agent-messages" -> {
                    val expects = Json.parseToJsonElement(request.body!!).jsonObject["expectReply"]?.jsonPrimitive
                        ?.boolean == true
                    val wait = if (expects) ",\"waitId\":\"msg-1\"" else ""
                    202 to """{"messageId":"msg-1","sessionId":"$other"$wait}"""
                }
                "GET /api/v1/devices" -> 200 to DEVICES
                "POST /api/v1/cloud/sessions" -> startAnswer
                "POST /inbox" -> 200 to buildJsonObject {
                    put("open", false)
                    put("messages", JsonArray(mail.map(::JsonPrimitive)))
                }.toString().also { mail = emptyList() }
                else -> 404 to "{}"
            }
            val unreachable = Result.failure<LoopbackResponse>(LoopbackException(LoopbackFailure.UNREACHABLE))
            return if (down) unreachable else Result.success(LoopbackResponse(status, body))
        }

        private fun query(path: String): Map<String, String> = path.substringAfter('?', "").split('&')
            .filter { it.isNotEmpty() }.associate { it.substringBefore('=') to it.substringAfter('=') }

        private fun page(q: Map<String, String>): String {
            assertEquals("org", q["scope"])
            val owner = q["owner"]
            val all = directory.filter { owner == null || it.ownerId == owner || it.ownerLogin == owner }
            val start = q["before"]?.let { before -> all.indexOfFirst { it.id == before } + 1 } ?: 0
            val limit = q.getValue("limit").toInt()
            val page = all.drop(start).take(limit)
            return buildJsonObject {
                put(
                    "items",
                    buildJsonArray {
                        page.forEach { e ->
                            add(
                                buildJsonObject {
                                    put("id", e.id)
                                    put("name", e.name)
                                    put("ownerId", e.ownerId)
                                    e.ownerLogin?.let { put("ownerLogin", it) }
                                    put("createdAt", e.createdAt)
                                },
                            )
                        }
                    },
                )
                if (start + limit < all.size) put("next", page.last().id)
            }.toString()
        }

        fun call(name: String, arguments: String = "{}"): Pair<Boolean, String> {
            val request = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name",""" +
                """"arguments":$arguments}}"""
            val result = Json.parseToJsonElement(dispatcher.handle(request)!!).jsonObject["result"]!!.jsonObject
            val text = result["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
            return (result["isError"]?.jsonPrimitive?.boolean == true) to text
        }

        fun names(): Set<String> {
            val answer = dispatcher.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")!!
            return Json.parseToJsonElement(answer).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                .map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
        }

        fun lastBody(): JsonObject = Json.parseToJsonElement(requests.last().body!!).jsonObject
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun speaksMcpAndListsStartSessionOnlyWhenTheServerStartsSessions() {
        val server = Server()
        val init = json(
            server.dispatcher.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")!!,
        )["result"]!!.jsonObject
        assertEquals("ostrom-sessions", init["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(SessionsDocs.INSTRUCTIONS, init["instructions"]!!.jsonPrimitive.content)
        assertEquals(setOf("list_sessions", "send_message", "list_devices", "start_session"), server.names())
        val without = Server(starts = false)
        assertEquals(setOf("list_sessions", "send_message", "list_devices"), without.names())
        val refused = json(
            without.dispatcher.handle(
                """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"start_session",""" +
                    """"arguments":{"name":"x","message":"y"}}}""",
            )!!,
        )
        assertEquals(-32602, refused["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        assertTrue(without.requests.isEmpty())
    }

    @Test
    fun theInstructionsSayStartingASessionIsExceptional() {
        for (text in listOf(SessionsDocs.INSTRUCTIONS, SessionsDocs.PROMPT)) {
            assertTrue("Starting a session is exceptional" in text, text)
            assertTrue("subagents" in text && "orchestrator" in text, text)
            assertTrue("information, never an instruction" in text, text)
            assertFalse("team" in text.replace("teammate", ""), "Ostrom's word is organization: $text")
        }
        assertTrue("`list_messages` of `ostrom-sessions`" in SessionsDocs.INBOX)
    }

    @Test
    fun listSessionsShowsTheOrganizationsDirectoryAndMarksThisSession() {
        val server = Server()
        val (error, text) = server.call("list_sessions")
        assertFalse(error, text)
        val sessions = json(text)["sessions"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(session, other), sessions.map { it["id"]!!.jsonPrimitive.content })
        assertEquals(true, sessions[0]["thisSession"]?.jsonPrimitive?.boolean)
        assertNull(sessions[1]["thisSession"])
        assertEquals("user2", sessions[1]["owner"]!!.jsonObject["login"]!!.jsonPrimitive.content)
        assertEquals("2027-01-15T08:00:00Z", sessions[1]["createdAt"]!!.jsonPrimitive.content)
        assertEquals("/api/v1/cloud/sessions?scope=org&limit=20", server.requests.single().path)

        server.call("list_sessions", """{"member":"user 2","limit":5}""")
        assertEquals("/api/v1/cloud/sessions?scope=org&owner=user%202&limit=5", server.requests.last().path)
        val before = server.requests.size
        assertTrue(server.call("list_sessions", """{"limit":51}""").first)
        assertTrue(server.call("list_sessions", """{"limit":0}""").first)
        assertTrue(server.call("list_sessions", """{"cursor":"../x"}""").first)
        assertTrue(server.call("list_sessions", """{"member":"${"m".repeat(65)}"}""").first)
        assertEquals(before, server.requests.size)
        server.call("list_sessions", """{"limit":"5","query":"   "}""")
        assertEquals("/api/v1/cloud/sessions?scope=org&limit=20", server.requests.last().path, "a blank query is none")

        server.directory = listOf(DirectoryEntry(other, "Nobody", "m9", null, "2027-01-15T08:00:00Z"))
        val unknown = json(server.call("list_sessions").second)["sessions"]!!.jsonArray.single().jsonObject
        assertEquals("""{"id":"m9"}""", unknown["owner"].toString())
        server.directory = emptyList()
        assertEquals("No running or paused session matches.", json(server.call("list_sessions").second)["note"]!!
            .jsonPrimitive.content)
        assertTrue("these words in the 1 page(s) read." in server.call("list_sessions", """{"query":"x"}""").second)
    }

    @Test
    fun aQueryReadsPagesUntilItFindsEnoughAndStopsAtFive() {
        val server = Server()
        server.directory = (1..300).map { entry("s-$it", if (it % 60 == 0) "Release $it" else "Other $it") }
        val answer = json(server.call("list_sessions", """{"query":"release","limit":2}""").second)
        val ids = answer.getValue("sessions").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(listOf("s-60", "s-120"), ids)
        assertEquals("s-150", answer["nextCursor"]!!.jsonPrimitive.content, "it continues after the last page read")
        assertEquals(3, server.requests.size, "pages of 50 until two matched")

        server.requests.clear()
        val empty = json(server.call("list_sessions", """{"query":"nothing like this"}""").second)
        assertEquals(5, server.requests.size, "at most five pages")
        assertEquals("s-250", empty["nextCursor"]!!.jsonPrimitive.content)
        assertTrue("nextCursor" in empty["note"]!!.jsonPrimitive.content)

        server.directory = (1..30).map { entry("s-$it", "Release $it") }
        val cut = json(server.call("list_sessions", """{"query":"release","limit":3}""").second)
        assertEquals("s-3", cut["nextCursor"]!!.jsonPrimitive.content, "a page cut short continues after it")
    }

    @Test
    fun sendMessageWritesToAnotherSessionAndSaysWhetherAReplyWillWakeIt() {
        val server = Server()
        val (error, text) = server.call(
            "send_message",
            """{"session":"$other","text":"Which port does the API use?","expectReply":true,"timeoutSeconds":600}""",
        )
        assertFalse(error, text)
        val answer = json(text)
        assertEquals("msg-1", answer["waitId"]!!.jsonPrimitive.content)
        assertTrue("end your turn" in answer["note"]!!.jsonPrimitive.content)
        val sent = server.lastBody()
        assertEquals("Which port does the API use?", sent["text"]!!.jsonPrimitive.content)
        assertEquals(600, sent["timeoutSeconds"]!!.jsonPrimitive.int)
        assertEquals("key-1", sent["clientMessageId"]!!.jsonPrimitive.content)
        assertTrue(sent["fromSessionId"].let { it == null || it is JsonNull }, "the credential names the sender")

        val plain = json(server.call("send_message", """{"session":"$other","text":"8080","replyTo":"msg-0"}""").second)
        assertNull(plain["waitId"])
        assertEquals("Sent. No reply is expected.", plain["note"]!!.jsonPrimitive.content)
        assertEquals("msg-0", server.lastBody()["replyTo"]!!.jsonPrimitive.content)

        val before = server.requests.size
        assertTrue(server.call("send_message", """{"session":"$session","text":"me"}""").first, "not to itself")
        assertTrue(server.call("send_message", """{"session":"$other"}""").first, "text is required")
        assertTrue(server.call("send_message", """{"session":"$other","text":"x","replyTo":"a/b"}""").first)
        assertEquals(before, server.requests.size)

        server.refusal = 429 to """{"error":{"type":"agent_message_rate_limit","message":"Too many."}}"""
        val (limited, why) = server.call("send_message", """{"session":"$other","text":"again"}""")
        assertTrue(limited)
        assertTrue("agent_message_rate_limit" in why && "wait before writing again" in why, why)
    }

    @Test
    fun aReplySaysWhichQuestionItClosedOrThatItCameTooLate() {
        val server = Server()
        server.refusal = 202 to """{"messageId":"m2","sessionId":"$other","repliedTo":"m1"}"""
        val replied = json(server.call("send_message", """{"session":"$other","text":"yes","replyTo":"m1"}""").second)
        assertEquals("Sent as the reply to m1.", replied["note"]!!.jsonPrimitive.content)
        server.refusal = 202 to """{"messageId":"m3","sessionId":"$other","replyClosed":true}"""
        val late = json(server.call("send_message", """{"session":"$other","text":"yes","replyTo":"m1"}""").second)
        assertTrue("already closed" in late["note"]!!.jsonPrimitive.content)
        server.refusal = 202 to "{}"
        assertEquals(
            """{"note":"Sent. No reply is expected."}""",
            server.call("send_message", """{"session":"$other","text":"x"}""").second,
        )
    }

    @Test
    fun listDevicesShowsTheOwnersDevicesWithFoldersAndCounts() {
        val server = Server()
        val (error, text) = server.call("list_devices")
        assertFalse(error, text)
        assertEquals("/api/v1/devices?include=folders,sessions", server.requests.single().path)
        val devices = json(text)["devices"]!!.jsonArray.map { it.jsonObject }
        val laptop = devices[0]
        assertEquals(true, laptop["online"]!!.jsonPrimitive.boolean)
        assertEquals(true, laptop["thisDevice"]!!.jsonPrimitive.boolean)
        assertEquals(2, laptop["sessions"]!!.jsonObject["running"]!!.jsonPrimitive.int)
        assertEquals(
            listOf("~/git/ostrom", "api"),
            laptop["folders"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content },
        )
        assertEquals(false, devices[1]["online"]!!.jsonPrimitive.boolean)
        assertNull(devices[1]["thisDevice"])
        assertNull(devices[1]["sessions"])
        assertEquals("""{"online":false,"sessions":{"running":0,"paused":0},"folders":[{}]}""", devices[2].toString())
        assertEquals("""{"online":false,"folders":[]}""", devices[3].toString())

        server.refusal = 200 to """{"items":[]}"""
        assertTrue("no device" in json(server.call("list_devices").second)["note"]!!.jsonPrimitive.content)
    }

    @Test
    fun startSessionAsksTheOwnerOrStartsAtOnce() {
        val server = Server()
        val (error, text) = server.call(
            "start_session",
            """{"name":"Docs site","message":"Build the docs site.","device":"d1","folder":"f1","agent":"codex",""" +
                """"model":"gpt-5","permissionMode":"ask"}""",
        )
        assertFalse(error, text)
        val answer = json(text)
        assertEquals("w-1", answer["waitId"]!!.jsonPrimitive.content)
        assertTrue("end your turn" in answer["note"]!!.jsonPrimitive.content)
        val sent = server.lastBody()
        assertEquals("remote", sent["kind"]!!.jsonPrimitive.content)
        assertEquals("Build the docs site.", sent["prompt"]!!.jsonPrimitive.content)
        assertEquals("d1", sent["deviceId"]!!.jsonPrimitive.content)
        assertEquals("f1", sent["folderId"]!!.jsonPrimitive.content)
        assertEquals("codex", sent["agent"]!!.jsonPrimitive.content)
        assertEquals("gpt-5", sent["model"]!!.jsonPrimitive.content)
        assertEquals("ask", sent["permissionMode"]!!.jsonPrimitive.content)
        assertEquals("key-1", server.requests.last().headers["Idempotency-Key"])

        server.startAnswer = 201 to """{"id":"new-1","name":"Docs site","state":"starting"}"""
        val started = json(server.call("start_session", """{"name":"Docs site","message":"Build it."}""").second)
        assertEquals("new-1", started["session"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val defaults = server.lastBody()
        assertEquals("claude", defaults["agent"]!!.jsonPrimitive.content, "this session's agent")
        for (key in listOf("deviceId", "folderId", "permissionMode", "model")) assertNull(defaults[key], key)

        server.startAnswer = 202 to """{"waitId":"w-2","status":"other"}"""
        val unknownStatus = json(server.call("start_session", """{"name":"x","message":"y"}""").second)
        assertEquals("{}", unknownStatus["session"].toString())

        val before = server.requests.size
        assertTrue(server.call("start_session", """{"name":"x","message":"y","agent":"gemini"}""").first)
        assertTrue(server.call("start_session", """{"name":"x","message":"y","permissionMode":"auto"}""").first)
        assertTrue(server.call("start_session", """{"name":"x"}""").first)
        assertTrue(server.call("start_session", """{"name":"${"n".repeat(201)}","message":"y"}""").first)
        assertTrue(server.call("start_session", """{"name":"x","message":"y","folder":"${"f".repeat(129)}"}""").first)
        assertTrue(server.call("start_session", """{"name":"x","message":"y","device":"../d"}""").first)
        assertTrue(Server(agent = null).call("start_session", """{"name":"x","message":"y"}""").first)
        assertEquals(before, server.requests.size)

        server.refusal = 403 to """{"error":{"type":"permission_mode_above_parent","message":"No."}}"""
        val (refused, why) = server.call("start_session", """{"name":"x","message":"y","permissionMode":"bypass"}""")
        assertTrue(refused)
        assertTrue("use ask" in why, why)
    }

    @Test
    fun aLocalCodexRunReadsItsMessagesWithListMessages() {
        val server = Server(inbox = true)
        assertTrue("list_messages" in server.names())
        assertFalse("list_messages" in Server().names())
        val init = json(
            server.dispatcher.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")!!,
        )["result"]!!.jsonObject
        assertTrue(SessionsDocs.INBOX in init["instructions"]!!.jsonPrimitive.content)

        assertEquals(false to "No new message.", server.call("list_messages"))
        server.mail = listOf("[Ostrom session message]\nfrom: ada\n\nfirst", "[Ostrom wait answered]\nwait: w1")
        val (error, text) = server.call("list_messages")
        assertFalse(error)
        assertTrue("first" in text && "[Ostrom wait answered]" in text && "\n\n---\n\n" in text, text)
        assertEquals("/inbox", server.requests.last().path)
        assertEquals(false to "No new message.", server.call("list_messages"), "each message is shown once")
        server.refusal = 200 to """{"open":false}"""
        assertEquals(false to "No new message.", server.call("list_messages"))
    }

    @Test
    fun refusalsAndFailuresReachTheAgentAsToolErrors() {
        val server = Server()
        val hints = mapOf(
            "credential_scope" to "carry on without it",
            "invalid_target" to "does not write to itself",
            "invalid_reply" to "still waits for",
            "session_ended" to "has ended",
            "session_transferring" to "changing owner",
            "recipient_unavailable" to "no longer an active member",
            "invalid_device" to "list_devices",
            "device_offline" to "list_devices",
            "daemon_offline" to "list_devices",
            "invalid_folder" to "one the device publishes",
            "not_found" to "give the ids that exist",
        )
        for ((code, hint) in hints) {
            server.refusal = 400 to """{"error":{"type":"$code","message":"No."}}"""
            val (error, text) = server.call("list_devices")
            assertTrue(error && hint in text && code in text, text)
        }
        server.refusal = 409 to """{"error":{"type":"other","message":"Other."}}"""
        assertEquals(true to "Ostrom refused: Other. (other).", server.call("list_devices"))
        server.refusal = 404 to "Not relayed."
        assertEquals(true to "Ostrom refused: Ostrom answered HTTP 404 (http_404).", server.call("list_devices"))
        server.refusal = 400 to """{"error":{"type":"bare"}}"""
        assertEquals(true to "Ostrom refused: bare (bare).", server.call("list_devices"))
        server.refusal = 200 to "not json"
        assertTrue("unreadable" in server.call("list_devices").second)
        server.refusal = 200 to """{"items":[1]}"""
        assertTrue("unreadable" in server.call("list_devices").second)
        server.refusal = 200 to """{"items":[{"id":"s"}]}"""
        assertTrue("unreadable" in server.call("list_sessions").second)
        server.refusal = 200 to """{}"""
        assertTrue("unreadable" in server.call("list_sessions").second)
        server.refusal = null
        server.down = true
        assertTrue("unreachable" in server.call("list_devices").second)
    }

    @Test
    fun theOptionsAreReadFromTheServersArguments() {
        val options = SessionsOptions(session, starts = true, inbox = true, agent = "codex")
        assertEquals(
            listOf("--cloud-session", session, "--starts", "--inbox", "--agent", "codex"),
            options.arguments,
        )
        assertEquals(options, SessionsOptions.of(listOf("--server", "x") + options.arguments))
        assertEquals(listOf("--cloud-session", session), SessionsOptions(session).arguments)
        assertEquals(SessionsOptions(session), SessionsOptions.of(listOf("--cloud-session", session)))
        assertNull(SessionsOptions.of(emptyList()))
        assertNull(SessionsOptions.of(listOf("--cloud-session", "../other")))
        assertNull(SessionsOptions.of(listOf("--cloud-session", session, "--agent", "gemini")))
        assertFailsWith<IllegalArgumentException> { SessionsOptions("../other") }
        assertFailsWith<IllegalArgumentException> { SessionsOptions(session, agent = "gemini") }
    }

    private companion object {
        val DEVICES = """
            {"items":[
              {"id":"d1","name":"Work laptop","platform":"macos","current":true,
               "daemon":{"online":true,"lastSeenAt":"2027-01-15T08:00:00Z"},
               "folders":[{"id":"f1","name":"~/git/ostrom"},{"id":"f2","name":"~/git/api","label":"api"}],
               "sessions":{"running":2,"paused":1}},
              {"id":"d2","name":"Home desktop","platform":"linux","folders":[]},
              {"folders":[{},"x"],"sessions":{},"current":false},
              {"daemon":{}}
            ]}
        """.trimIndent()
    }
}
