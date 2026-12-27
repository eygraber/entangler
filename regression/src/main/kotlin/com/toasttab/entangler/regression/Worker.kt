package com.toasttab.entangler.regression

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
import kotlin.io.path.useLines

/** The worker of an [installation], reached over its socket and through its launcher. */
internal class Worker(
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

    /** The events the worker logged that name [session], oldest first. */
    fun eventsOf(session: String): List<JsonObject> =
        installation.events.useLines { lines ->
            lines.filter { session in it }.mapNotNull { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }.toList()
        }
}

/** The launcher commands [text] names, in the order it names them. */
internal fun named(text: String, launcher: String): List<String> =
    Regex(Regex.escape(launcher) + " ([a-z-]+)").findAll(text).map { it.groupValues[1] }.toList()

/** The string at [key], or null when there is none. */
internal fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** The object at [key], or an empty one when there is none. */
internal fun JsonObject.child(key: String): JsonObject =
    this[key] as? JsonObject ?: JsonObject(emptyMap())

/** The elements of the array at [key], or none when there is no array. */
internal fun JsonObject.items(key: String): List<JsonElement> =
    this[key] as? JsonArray ?: emptyList()

/** Whether the value at [key] is present and is not null, false, zero or empty. */
internal fun JsonObject.has(key: String): Boolean =
    when (val value = this[key]) {
        null, JsonNull -> false
        is JsonObject -> value.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonPrimitive -> if (value.isString) value.content.isNotEmpty() else value.booleanOrNull ?: (value.doubleOrNull != 0.0)
    }
