/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.client

import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import kotlin.io.path.exists
import kotlin.io.path.useLines

/** The worker of an [installation], reached over its socket and through its launcher. */
class Worker(
    private val installation: Installation
) {
    /**
     * Sends [request] over the worker's socket and returns its reply, read up to the line the worker ends a reply with and
     * no further. Throws when the connection closes before that line.
     */
    fun ask(request: String): String =
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(installation.socket))
            Channels.newOutputStream(channel).write("$ASK$request".toByteArray())
            channel.shutdownOutput()
            val input = Channels.newInputStream(channel).buffered()
            val reply = ByteArrayOutputStream()
            var last = -1
            while (true) {
                val byte = input.read()
                if (byte < 0) {
                    throw IOException("the worker went away before it answered")
                }
                if (last == SEPARATOR && byte == '\n'.code) {
                    break
                }
                if (last >= 0) {
                    reply.write(last)
                }
                last = byte
            }
            reply.toString(Charsets.UTF_8)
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
            throw refusal("the worker's mode is '$mode': run `bin/entangle mode on` first")
        }
    }

    /**
     * The session of [harness] whose event the worker logged last, among those logged at [since] or later, in milliseconds
     * since the epoch. Null when it logged none. It is how a session is found whose harness prints no id.
     */
    fun latest(harness: String, since: Long): String? {
        if (!installation.events.exists()) {
            return null
        }
        return installation.events.useLines { lines ->
            lines
                .filter { harness in it }
                .mapNotNull(LoggedEvent::read)
                .lastOrNull { it.harness == harness && it.at >= since }
                ?.session
        }
    }

    /** The events the worker logged for [session], oldest first, and none when it has no log. */
    fun eventsOf(session: String): List<LoggedEvent> {
        if (!installation.events.exists()) {
            return emptyList()
        }
        return installation.events.useLines { lines ->
            lines
                .filter { session in it }
                .mapNotNull(LoggedEvent::read)
                .filter {
                    it.session ==
                        session
                }
                .toList()
        }
    }
}

/**
 * The id of the session a harness printed [events] for: the first id one of them names, in a field for a session's id or as
 * the `id` of a record whose `type` is `session`.
 */
@Suppress("NoRawJson")
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event ->
        val keys = if (event.text("type") == SESSION_RECORD) SESSION_KEYS + "id" else SESSION_KEYS
        keys.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } }
    }

private const val ASK = "ASK "

/** The byte that, alone on a line, ends the worker's reply to a request that starts with [ASK]. */
private const val SEPARATOR = 0x1E
private val SESSION_KEYS = listOf("session_id", "thread_id", "conversation_id", "sessionID")
private const val SESSION_RECORD = "session"
