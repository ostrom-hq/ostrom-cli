// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import run.ostrom.cli.platform.LoopbackHttp
import run.ostrom.cli.platform.LoopbackRequest

/**
 * Ostrom refused a call of the session tools ([code] is its stable error key, `credential_scope`,
 * `agent_message_rate_limit`…), or could not be reached ([code] `unreachable`, [status] null). [message] is Ostrom's
 * reason, never a body it did not mean as one.
 */
class SessionsApiException(val code: String, val status: Int?, message: String) : Exception(message)

/**
 * One session of the organization's directory (ostrom-core's `CloudSessionDirectoryEntry`).
 *
 * @property ownerLogin The owner's login; null when the member could not be read.
 * @property createdAt ISO 8601.
 */
data class DirectoryEntry(
    val id: String,
    val name: String,
    val ownerId: String,
    val ownerLogin: String?,
    val createdAt: String,
)

/**
 * A page of the directory, newest first; [next] is the `before` of the following page (`CloudSessionDirectoryPage`).
 */
data class DirectoryPage(val items: List<DirectoryEntry>, val next: String?)

/**
 * The routes the `ostrom-sessions` tools call (ostrom-core, `runners.cloud.directory.v1`,
 * `runners.cloud.agentmessages.v1`, `runners.cloud.startrequests.v1`, `devices.details.v1`): through the launch's local
 * relay, which adds the launch's agent token and relays these calls only, or straight to the server in a cloud
 * session's container. Who may do what is Ostrom's decision, never this side's. Every call throws
 * [SessionsApiException] for a refusal.
 */
interface SessionsApi {
    /** A page of the organization's directory (`GET /api/v1/cloud/sessions?scope=org`). */
    fun directory(owner: String?, before: String?, limit: Int): DirectoryPage

    /** Writes to session [session] (`POST /api/v1/cloud/sessions/{id}/agent-messages`): the `AgentMessage`. */
    fun send(session: String, request: JsonObject): JsonObject

    /** The owner's devices with their folders and hosted sessions (`GET /api/v1/devices?include=folders,sessions`). */
    fun devices(): List<JsonObject>

    /**
     * Asks to start a session (`POST /api/v1/cloud/sessions`, with [idempotencyKey]): the owner's wait
     * (`CloudSessionApproval`, `202`) or the session created.
     */
    fun start(request: JsonObject, idempotencyKey: String): JsonObject

    /**
     * What is queued for this session (messages from other sessions, a wait's answer), handed over once and at once:
     * the relay's `POST /inbox`, which asks `POST /api/v1/waits/wake` with `waitMillis` 0. Under a local relay only.
     */
    fun inbox(): List<String>
}

/**
 * [SessionsApi] over [http] (the launch's local relay on `127.0.0.1:[port]` with the agent's capability [token], or a
 * cloud session's direct exchange with its agent token).
 *
 * @param timeoutMillis The bound of one call.
 */
class RelaySessionsApi(
    private val http: LoopbackHttp,
    private val port: Int,
    private val token: String,
    private val timeoutMillis: Int = CALL_MILLIS,
) : SessionsApi {
    override fun directory(owner: String?, before: String?, limit: Int): DirectoryPage {
        val query = listOfNotNull("scope=org", owner?.let { "owner=${escape(it)}" }, before?.let { "before=$it" })
        val body = objectOf(call("GET", "$SESSIONS?${(query + "limit=$limit").joinToString("&")}", null))
        val items = (body["items"] as? JsonArray ?: unreadable()).map { entry(it as? JsonObject ?: unreadable()) }
        return DirectoryPage(items, body.text("next"))
    }

    override fun send(session: String, request: JsonObject): JsonObject =
        objectOf(call("POST", "$SESSIONS/$session/agent-messages", request.toString()))

    override fun devices(): List<JsonObject> {
        val body = objectOf(call("GET", "$DEVICES?include=folders,sessions", null))
        return (body["items"] as? JsonArray ?: unreadable()).map { it as? JsonObject ?: unreadable() }
    }

    override fun start(request: JsonObject, idempotencyKey: String): JsonObject =
        objectOf(call("POST", SESSIONS, request.toString(), mapOf(IDEMPOTENCY_KEY to idempotencyKey)))

    override fun inbox(): List<String> {
        val messages = objectOf(call("POST", INBOX, "{}"))["messages"] as? JsonArray ?: return emptyList()
        return messages.filterIsInstance<JsonPrimitive>().filter { it.isString }.map { it.content }
    }

    private fun call(method: String, path: String, body: String?, headers: Map<String, String> = emptyMap()): String {
        val request = LoopbackRequest(method, path, mapOf("Authorization" to "Bearer $token") + headers, body)
        val response = http.exchange(port, request, timeoutMillis).getOrElse {
            throw SessionsApiException(UNREACHABLE, null, "Ostrom could not be reached (${it.message})")
        }
        if (response.status !in SUCCESS) throw refusal(response.status, response.body)
        return response.body
    }

    /** Ostrom's refusal is `{"error":{"type","message"}}`; the relay's own refusals are plain text. */
    private fun refusal(status: Int, body: String): SessionsApiException {
        val error = parsed(body)?.get("error") as? JsonObject
        val type = error?.text("type")
        return if (type == null) {
            SessionsApiException("http_$status", status, "Ostrom answered HTTP $status")
        } else {
            SessionsApiException(type, status, error.text("message") ?: type)
        }
    }

    private fun entry(item: JsonObject) = DirectoryEntry(
        id = item.text("id") ?: unreadable(),
        name = item.text("name") ?: unreadable(),
        ownerId = item.text("ownerId") ?: unreadable(),
        ownerLogin = item.text("ownerLogin"),
        createdAt = item.text("createdAt") ?: unreadable(),
    )

    private fun objectOf(body: String): JsonObject = parsed(body) ?: unreadable()

    /** The limits and keys of the session tools' calls. */
    companion object {
        /** One call to Ostrom, as the memory's. */
        const val CALL_MILLIS = 20_000

        /** The key of a call that did not reach Ostrom. */
        const val UNREACHABLE = "unreachable"

        /** The key of an answer that is not what the contract says. */
        const val UNREADABLE = "unreadable"

        /** The relay's own route for [inbox]. */
        const val INBOX = "/inbox"

        private const val SESSIONS = "/api/v1/cloud/sessions"
        private const val DEVICES = "/api/v1/devices"

        /** ostrom-core's `Idempotency.KEY_HEADER`. */
        private const val IDEMPOTENCY_KEY = "Idempotency-Key"
        private val SUCCESS = 200..299
        private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        private const val HEX = "0123456789ABCDEF"
        private const val NIBBLE = 4
        private const val LOW = 0x0F
        private const val BYTE = 0xFF

        private fun unreadable(): Nothing =
            throw SessionsApiException(UNREADABLE, null, "Ostrom's answer could not be read")

        private fun parsed(body: String): JsonObject? = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            null
        }

        /** [value] percent-encoded, byte by byte of its UTF-8. */
        private fun escape(value: String): String = buildString {
            for (byte in value.encodeToByteArray()) {
                val code = byte.toInt() and BYTE
                if (code.toChar() in UNRESERVED) {
                    append(code.toChar())
                } else {
                    append('%').append(HEX[code shr NIBBLE]).append(HEX[code and LOW])
                }
            }
        }
    }
}

/** The string [name], or null when absent or not a string. */
internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The object [name], or null. */
internal fun JsonObject.child(name: String): JsonObject? = this[name] as? JsonObject

/** The element [name] as a boolean (`true` only), false otherwise. */
internal fun JsonElement?.isTrue(): Boolean = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
