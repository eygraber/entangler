package com.toasttab.entangler.regression

import java.nio.file.Path
import kotlin.io.path.isExecutable

/** The entangler checkout the regression commands run from: the worker's files in it and the to-do app's checkouts. */
internal class Installation(
    val home: Path
) {
    val socket: Path = home.resolve("var/run/worker.sock")
    val launcher: Path = home.resolve("bin/entangle")
    val events: Path = home.resolve("var/log/events.jsonl")
    val fixture: Path = home.resolve("regression/todo")
    val checkouts: Path = home.resolve("var/regression")
    val main: Path = checkouts.resolve("todo")
    val worktree: Path = checkouts.resolve("todo-work")

    companion object {
        /** The installation whose launcher is in the closest directory at or above [start]. */
        fun above(start: Path): Installation =
            generateSequence(start.toAbsolutePath()) { it.parent }
                .firstOrNull { it.resolve("bin/entangle").isExecutable() }
                ?.let { Installation(it.toRealPath()) }
                ?: error("no entangler checkout at or above $start")

        /** The installation this program was built in. */
        fun current(): Installation =
            above(Path.of(Installation::class.java.protectionDomain.codeSource.location.toURI()))
    }
}
