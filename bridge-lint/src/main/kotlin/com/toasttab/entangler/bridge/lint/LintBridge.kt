package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.toasttab.entangler.bridge.EventThread
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.function.Function

/**
 * Runs lint's command-line entry point on one Kotlin file while keeping the compiler environment for its classpath alive between
 * requests. Calls for different environments may overlap. Calls for the same environment take turns.
 *
 * Request keys: `args` (lint's command line), `environment` (names everything the compiler environment is built from), `limit`
 * (environments to keep), `empty` (an existing empty directory), `path` (the file as the lint project lists it) and `content`.
 * Reply keys: `exit` (lint's exit code), `reused` (an earlier run built the environment) and `served` (lint analyzed the in-memory
 * content; a reply without it must not be used).
 *
 * A request with `command` set to `trim` closes the environments unused for `idleMillis`, then the least recently used beyond
 * `keep`. With `count` it reports how many are alive.
 */
class LintBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val environments = Environments()

    init {
        EventThread.retire()
    }

    override fun apply(request: Map<String, Any?>): Map<String, Any?> =
        when (request["command"]) {
            "trim" -> mapOf("closed" to environments.trim(request["idleMillis"] as Long, request["keep"] as Int))
            "count" -> mapOf("count" to environments.count())
            else -> analyze(request)
        }

    override fun close() {
        environments.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    private fun analyze(request: Map<String, Any?>): Map<String, Any?> {
        val seat = environments.enter(request["environment"] as String)
        try {
            val main = PooledMain(seat, File(request["empty"] as String), File(request["path"] as String), request["content"] as String)
            val exit = main.run((request["args"] as List<*>).map { it as String }.toTypedArray())
            return mapOf("exit" to exit, "reused" to main.reused, "served" to main.served)
        } finally {
            environments.leave(seat, request["limit"] as Int)
        }
    }
}

/** The place of one compiler environment, held by one run at a time. */
class Seat internal constructor(internal val key: String) {
    internal val turn = ReentrantLock()
    internal var users = 0
    internal var usedAt = 0L

    /** The environment an earlier run left here. Null until a run builds one, and again after a run that failed. */
    var environment: UastEnvironment? = null
}

/** Compiler environments that outlive a lint run, least recently used first. */
class Environments : AutoCloseable {
    private val pooling = ReentrantLock()
    private val seats = mutableMapOf<String, Seat>()

    /** Waits for the environment named [key] to be free and takes it. */
    fun enter(key: String): Seat {
        val seat =
            pooling.withLock {
                seats.getOrPut(key) { Seat(key) }.also { it.users++ }
            }
        seat.turn.lock()
        return seat
    }

    /** Gives the seat back and disposes the least recently used free environments beyond [limit]. */
    fun leave(seat: Seat, limit: Int) {
        seat.turn.unlock()
        val closing =
            pooling.withLock {
                seat.users--
                seat.usedAt = System.nanoTime()
                val evicted = seats.values.filter { it.users == 0 }.sortedBy { it.usedAt }.take((seats.size - limit).coerceAtLeast(0))
                evicted.forEach { seats.remove(it.key) }
                evicted
            }
        closing.forEach(::dispose)
    }

    fun trim(idleMillis: Long, keep: Int): Int {
        val closing =
            pooling.withLock {
                val now = System.nanoTime()
                val idle = seats.values.filter { it.users == 0 }.sortedBy { it.usedAt }
                val expired = idle.filter { now - it.usedAt > idleMillis * 1_000_000 }
                val chosen = expired + (idle - expired.toSet()).take((seats.size - expired.size - keep).coerceAtLeast(0))
                chosen.forEach { seats.remove(it.key) }
                chosen
            }
        closing.forEach(::dispose)
        return closing.size
    }

    fun count(): Int =
        pooling.withLock { seats.values.count { it.environment != null } }

    override fun close() {
        val all =
            pooling.withLock {
                seats.values.toList().also { seats.clear() }
            }
        all.forEach(::dispose)
    }

    private fun dispose(seat: Seat) {
        seat.environment?.dispose()
        seat.environment = null
    }
}
