package com.toasttab.entangler.client

import java.nio.file.Path
import kotlin.io.path.isExecutable

/** An entangler checkout: the worker's files under its [home]. */
class Installation(
    val home: Path
) {
    val socket: Path = home.resolve("var/run/worker.sock")
    val launcher: Path = home.resolve("bin/entangle")
    val events: Path = home.resolve("var/log/events.jsonl")
    val port: Path = home.resolve("var/port")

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
