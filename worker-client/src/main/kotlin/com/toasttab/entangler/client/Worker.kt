package com.toasttab.entangler.client

import com.github.ajalt.clikt.core.PrintMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import kotlin.io.path.exists
import kotlin.io.path.useLines

/** The worker of an [installation], reached over its socket and through its launcher. */
class Worker(
    private val installation: Installation
) {
    /** Sends [request] over the worker's socket and returns its whole reply. */
    fun ask(request: String): String =
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(installation.socket))
            val bytes = ByteBuffer.wrap(request.toByteArray())
            while (bytes.hasRemaining()) {
                channel.write(bytes)
            }
            channel.shutdownOutput()
            Channels.newInputStream(channel).readAllBytes().decodeToString()
        }

    /** What the launcher prints when run with [words], whether or not it succeeds. */
    fun launcher(vararg words: String): String =
        run(listOf(installation.launcher.toString(), *words)).output

    /** Starts the worker when it is not running. Throws when it does not start. */
    fun start() {
        val status = ProcessBuilder(installation.launcher.toString(), "start").inheritIO().start().waitFor()
        check(status == 0) { "${installation.launcher} start ended with $status" }
    }

    /** Starts the worker when it is not running and ends the program unless the worker tells agents what it finds. */
    fun requireTelling() {
        start()
        val mode = launcher("mode").trim()
        if ("ON" !in mode.uppercase()) {
            throw PrintMessage("the worker's mode is '$mode': run `bin/entangle mode on` first", statusCode = 1, printError = true)
        }
    }

    /** The events the worker logged that name [session], oldest first, and none when it has no log. */
    fun eventsOf(session: String): List<JsonObject> =
        if (installation.events.exists()) installation.events.useLines { lines -> objects(lines.filter { session in it }) } else emptyList()
}

/** The JSON objects among [lines], which hold one each, passing over every line that holds anything else. */
fun objects(lines: Sequence<String>): List<JsonObject> =
    lines.mapNotNull { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }.toList()

/** The id of the session a harness printed [events] for: the first id one of them names. */
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event -> SESSION_KEYS.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } } }

/** The string at [key], or null when there is none. */
fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** The object at [key], or an empty one when there is none. */
fun JsonObject.child(key: String): JsonObject =
    this[key] as? JsonObject ?: JsonObject(emptyMap())

/** The elements of the array at [key], or none when there is no array. */
fun JsonObject.items(key: String): List<JsonElement> =
    this[key] as? JsonArray ?: emptyList()

/** Whether the value at [key] is present and is not null, false, zero or empty. */
fun JsonObject.has(key: String): Boolean =
    when (val value = this[key]) {
        null, JsonNull -> false
        is JsonObject -> value.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonPrimitive -> if (value.isString) value.content.isNotEmpty() else value.booleanOrNull ?: (value.doubleOrNull != 0.0)
    }

private val SESSION_KEYS = listOf("session_id", "thread_id")
