// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.relay

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import kotlin.time.Duration

/** 256 KiB: a first message of 30,000 characters or a message of 16,000, in any script, with its JSON. */
internal const val SESSIONS_BODY_LIMIT = 256 * 1024

/** ostrom-core's `Idempotency.KEY_HEADER` and `Idempotency.PATTERN`. */
internal const val IDEMPOTENCY_KEY = "Idempotency-Key"
private val IDEMPOTENCY_VALUE = Regex("[A-Za-z0-9._:-]{1,128}")

/** The directory's query (`scope=org`, and its owner, cursor and page size), and the devices' details. */
private const val ORG_SCOPE = "org"
private val DIRECTORY_PARAMETERS = setOf("scope", "owner", "before", "limit")
private const val INCLUDE = "include"
private val DEVICE_DETAILS = setOf("folders", "sessions")

/**
 * The calls of the agent's `ostrom-sessions` server (TeamCode's `sessionsRelay`), forwarded as they came with the
 * launch's agent token, which acts for the launch's cloud session only (scope `sessions:session`): the relay carries
 * them only for a launch that has one ([RelayConfig.sessions]). Before anything reaches Ostrom, a query other than the
 * tools' is refused (400: the directory only with `scope=org`, the devices with their details only, none on a write,
 * each parameter once), and so is more than one `Idempotency-Key` or a malformed one. None of the agent's other headers
 * is copied. Also the inbox (`POST /inbox`), which reads what is queued for the session the relay knows.
 */
internal class SessionsForwarder(
    private val config: RelayConfig,
    private val client: HttpClient,
    private val exchange: UpstreamExchange,
    private val timeout: Duration,
    private val session: AgentSession,
) {
    /** [call] to the inbox ([RelayTarget.Inbox]) or to the session tools' routes. */
    suspend fun handle(call: ApplicationCall, target: RelayTarget) {
        if (target is RelayTarget.Inbox) inbox(call) else forward(call)
    }

    /** Forwards [call] when its query and headers are the tools'. */
    private suspend fun forward(call: ApplicationCall) {
        val method = call.request.httpMethod
        val path = call.request.path()
        // two keys join with a comma, which no key holds
        val key = call.request.headers.getAll(IDEMPOTENCY_KEY).orEmpty().joinToString(",").ifEmpty { null }
        when {
            !acceptsQuery(method, path, call.request.queryParameters) ->
                call.respondText(NOT_RELAYED, status = HttpStatusCode.BadRequest)
            key != null && !IDEMPOTENCY_VALUE.matches(key) ->
                call.respondText(INVALID_HEADER, status = HttpStatusCode.BadRequest)
            else -> {
                val body = call.receiveBounded(SESSIONS_BODY_LIMIT)
                if (body == null) call.respondTooLarge() else relay(call, method, path, body, key)
            }
        }
    }

    /**
     * `POST /inbox`: `POST /api/v1/waits/wake` with `waitMillis` 0 for the session the relay knows, which hands over
     * what is queued and never holds; nothing of the caller's request goes along.
     */
    private suspend fun inbox(call: ApplicationCall) {
        val known = session.current
        exchange.run(call, client, timeout, {
            method = HttpMethod.Post
            url(config.serverUrl + WAITS_WAKE)
            known?.let { url.parameters.append(SESSION, it) }
            identify(config)
            setBody(ByteArrayContent(NO_WAIT, ContentType.Application.Json))
        }) { response -> answer(call, response) }
    }

    private suspend fun relay(call: ApplicationCall, method: HttpMethod, path: String, body: ByteArray, key: String?) {
        val query = call.request.queryString()
        val target = config.serverUrl + path + (if (query.isEmpty()) "" else "?$query")
        exchange.run(call, client, timeout, {
            this.method = method
            url(target)
            identify(config)
            key?.let { header(IDEMPOTENCY_KEY, it) }
            if (method == HttpMethod.Post) setBody(ByteArrayContent(body, ContentType.Application.Json))
        }) { response -> answer(call, response) }
    }

    /** Ostrom's answer as it came, JSON unless it says otherwise. */
    private suspend fun answer(call: ApplicationCall, response: HttpResponse) {
        val type = response.contentType() ?: ContentType.Application.Json
        call.respondBytes(response.bodyAsBytes(), type, response.status)
    }
}

private const val NOT_RELAYED = "This query is not relayed."
private const val INVALID_HEADER = "Invalid request header."
private const val SESSION = "session"
private val NO_WAIT = """{"waitMillis":0}""".encodeToByteArray()

/**
 * The query strings `ostrom-sessions`' routes accept (TeamCode's `sessionsRelayQuery`): the directory only with
 * `scope=org` (and its owner, before and limit), the devices with `include` details only, and none on a write. Each
 * parameter at most once.
 */
internal fun acceptsQuery(method: HttpMethod, path: String, parameters: Parameters): Boolean {
    val names = parameters.names()
    return when {
        parameters.entries().any { it.value.size != 1 } -> false
        method != HttpMethod.Get -> parameters.isEmpty()
        path == CLOUD_SESSIONS -> parameters["scope"] == ORG_SCOPE && names.all { it in DIRECTORY_PARAMETERS }
        else -> names.all { it == INCLUDE } &&
            (parameters[INCLUDE]?.let { details -> details.split(',').all { it in DEVICE_DETAILS } } ?: true)
    }
}

/** The session tools' routes (only for a launch that has them) and the inbox (the hooks', and theirs). */
internal fun sessionsTarget(method: HttpMethod, path: String, sessions: Boolean): RelayTarget? = when {
    sessions && sessionsRoute(method, path) -> RelayTarget.Sessions
    path == INBOX && method == HttpMethod.Post -> RelayTarget.Inbox(agentMayRead = sessions)
    else -> null
}

/** Whether [method] [path] is one of `ostrom-sessions`' calls. */
private fun sessionsRoute(method: HttpMethod, path: String): Boolean = when (method) {
    HttpMethod.Get -> path == CLOUD_SESSIONS || path == DEVICES
    HttpMethod.Post -> path == CLOUD_SESSIONS || AGENT_MESSAGES.matches(path)
    else -> false
}

private val AGENT_MESSAGES = Regex("$CLOUD_SESSIONS/[a-zA-Z0-9-]{1,36}/agent-messages")
