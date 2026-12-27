package com.toasttab.entangler.client

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.useLines

/** An entangler checkout: the worker's files in it and the to-do app's checkouts. */
class Installation(
    val home: Path
) {
    val socket: Path = home.resolve("var/run/worker.sock")
    val launcher: Path = home.resolve("bin/entangle")
    val events: Path = home.resolve("var/log/events.jsonl")
    val fixture: Path = home.resolve("regression/todo")
    val checkouts: Path = home.resolve("var/regression")
    val main: Path = checkouts.resolve("todo")
    val worktree: Path = checkouts.resolve("todo-work")

    /** The events the worker logged that name [session], oldest first, and none when it has no log. */
    fun eventsOf(session: String): List<JsonObject> =
        if (events.exists()) events.useLines { lines -> objects(lines.filter { session in it }) } else emptyList()

    companion object {
        /** The installation whose launcher is in the closest directory at or above [start]. */
        fun above(start: Path): Installation =
            generateSequence(start.toAbsolutePath()) { it.parent }
                .firstOrNull { it.resolve("bin/entangle").isExecutable() }
                ?.let { Installation(it.toRealPath()) }
                ?: error("no entangler checkout at or above $start")

        /** The installation the running program was built in. */
        fun current(): Installation =
            above(Path.of(Installation::class.java.protectionDomain.codeSource.location.toURI()))
    }
}
