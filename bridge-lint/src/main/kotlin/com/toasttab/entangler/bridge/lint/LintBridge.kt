package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Place
import com.toasttab.entangler.bridge.Places
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import java.io.File
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs lint's command-line entry point on one Kotlin file while keeping the compiler environment for its classpath alive between
 * requests. Calls for different environments may overlap. Calls for the same environment take turns.
 *
 * Request keys: `args` (lint's command line), `environment` (names everything the compiler environment is built from), `limit`
 * (environments to keep), `empty` (an existing empty directory), `path` (the file as the lint project lists it) and `content`.
 * Reply keys: `exit` (lint's exit code), `reused` (an earlier run built the environment) and `served` (lint analyzed the in-memory
 * content; a reply without it must not be used).
 *
 * A request with `command` set to `trim` closes the environments unused for `idle`, then the least recently used beyond
 * `keep`. With `count` it reports how many are alive.
 */
class LintBridge :
    Bridge,
    AutoCloseable {
    private val seats =
        Places<Seat>(InstantSource.system()) { seat ->
            seat.environment?.dispose()
            seat.environment = null
        }

    init {
        EventThread.retire()
    }

    override fun apply(request: Request): Reply =
        when (request["command"]) {
            "trim" -> mapOf("closed" to seats.trim(request["idle"] as Duration, request["keep"] as Int))
            "count" -> mapOf("count" to seats.all().count { it.environment != null })
            else -> analyze(request)
        }

    override fun close() {
        seats.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    private fun analyze(request: Request): Reply {
        val seat = seats.enter(request["environment"] as String) { Seat(request["environment"] as String) }
        try {
            return seat.turn.withLock {
                val main = PooledMain(seat, File(request["empty"] as String), File(request["path"] as String), request["content"] as String)
                val exit = main.run((request["args"] as List<*>).map { it as String }.toTypedArray())
                mapOf("exit" to exit, "reused" to main.reused, "served" to main.served)
            }
        } finally {
            seats.leave(seat, request["limit"] as Int)
        }
    }
}

/** The place of one compiler environment, held by one run at a time. */
class Seat internal constructor(
    key: String
) : Place(key) {
    internal val turn = ReentrantLock()

    /** The environment an earlier run left here. Null until a run builds one, and again after a run that failed. */
    @Volatile
    var environment: UastEnvironment? = null
}
