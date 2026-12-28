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

import kotlinx.serialization.json.JsonObject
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
    /** Sends [request] over the worker's socket and returns its whole reply. */
    fun ask(request: String): String =
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(installation.socket))
            Channels.newOutputStream(channel).write(request.toByteArray())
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
            throw refusal("the worker's mode is '$mode': run `bin/entangle mode on` first")
        }
    }

    /** The events the worker logged for [session], oldest first, and none when it has no log. */
    fun eventsOf(session: String): List<JsonObject> {
        if (!installation.events.exists()) {
            return emptyList()
        }
        return installation.events.useLines { lines -> objects(lines.filter { session in it }).filter { it.text("session") == session } }
    }
}

/** The id of the session a harness printed [events] for: the first id one of them names. */
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event -> SESSION_KEYS.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } } }

private val SESSION_KEYS = listOf("session_id", "thread_id")
