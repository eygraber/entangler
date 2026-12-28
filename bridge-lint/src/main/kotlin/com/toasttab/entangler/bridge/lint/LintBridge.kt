package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Place
import com.toasttab.entangler.bridge.Places
import com.toasttab.entangler.bridge.protocol.LintProtocol
import com.toasttab.entangler.bridge.protocol.LintReply
import com.toasttab.entangler.bridge.protocol.LintRequest
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs lint's command-line entry point on one Kotlin file while keeping the compiler environment for its classpath alive between
 * requests. Calls for different environments may overlap. Calls for the same environment take turns.
 */
class LintBridge :
    LintProtocol,
    AutoCloseable {
    private val seats = Places(InstantSource.system(), Seat::dispose)

    init {
        EventThread.retire()
    }

    override fun trim(idle: Duration): Int =
        seats.trim(idle)

    override fun release(environments: List<String>): Int =
        seats.release(environments)

    override fun count(): Int =
        seats.all().count { it.environment != null }

    override fun close() {
        seats.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    override fun analyze(request: LintRequest): LintReply {
        val seat = seats.enter(request.environment) { Seat(request.environment) }
        try {
            return seat.turn.withLock {
                val beside = request.beside.associate { Path.of(it.path) to it.content }
                val main =
                    PooledMain(
                        seat,
                        File(request.empty),
                        File(request.path),
                        request.content,
                        beside,
                        request.checkTestSources,
                        request.everyResource,
                        request.mergedManifest,
                    )
                val exit = main.run(request.args.toTypedArray())
                check(main.served) { "lint did not analyze the in-memory content" }
                LintReply(exit, main.reused, main.readManifest, main.gathered.toList(), main.leftOut)
            }
        } finally {
            seats.leave(seat, request.limit)
        }
    }
}

/** The place of one compiler environment, held by one run at a time. */
class Seat internal constructor(
    key: String
) : Place(key) {
    internal val turn = ReentrantLock(true)

    /** The environment an earlier run left here. Null until a run builds one, and again after a run that failed. */
    @Volatile
    var environment: UastEnvironment? = null

    /** Lets go of the environment, when a run left one. */
    fun dispose() {
        environment?.dispose()
        environment = null
    }
}
