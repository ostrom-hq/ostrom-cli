// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.todo

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import run.ostrom.cli.platform.LoopbackHttp
import run.ostrom.cli.platform.LoopbackRequest

/** The relay's inbox: what is queued for the session it knows, handed over once without waiting (docs/SESSIONS.md). */
private const val INBOX = "/inbox"

/** One read of the inbox: a slower one is an infrastructure problem, never a reason to hold the agent. */
private const val INBOX_MILLIS = 5_000

private val SUCCESS = 200..299

/**
 * What is queued for the session right now (messages from other sessions, a late answer), through the launch's relay
 * on `127.0.0.1:[port]` with the hooks' capability [token]: TeamCode's `TodoStop.pending`. Empty when there is nothing,
 * or when the relay or Ostrom cannot be asked; nothing is lost then, it stays queued.
 */
internal fun pendingMessages(http: LoopbackHttp, port: Int, token: String): List<String> {
    val request = LoopbackRequest("POST", INBOX, mapOf("Authorization" to "Bearer $token"), "{}")
    val response = http.exchange(port, request, INBOX_MILLIS).getOrNull()?.takeIf { it.status in SUCCESS }
    val messages = response?.let { objectOf(it.body)?.get("messages") as? JsonArray }.orEmpty()
    return messages.filterIsInstance<JsonPrimitive>().filter { it.isString }.map { it.content }
}

/**
 * The todo's block [answer] (`{"decision":"block","reason":…}`) with [messages] after its reason (TeamCode's
 * `TodoStop.withMessages`); [answer] itself when there are none or it has no reason.
 */
internal fun withMessages(answer: String, messages: List<String>): String {
    val body = objectOf(answer).takeIf { messages.isNotEmpty() }
    val reason = (body?.get("reason") as? JsonPrimitive)?.takeIf { it.isString }?.content
    return if (body == null || reason == null) {
        answer
    } else {
        JsonObject(body + ("reason" to JsonPrimitive((listOf(reason) + messages).joinToString("\n\n")))).toString()
    }
}

private fun objectOf(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: SerializationException) {
    null
}
