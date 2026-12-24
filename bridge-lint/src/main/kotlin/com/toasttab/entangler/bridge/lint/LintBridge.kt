package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import java.io.File
import java.util.function.Function

/**
 * Runs lint's command-line entry point on one Kotlin file while keeping the compiler environment for its classpath alive between
 * requests.
 *
 * Request keys: `args` (lint's command line), `environment` (names everything the compiler environment is built from), `limit`
 * (environments to keep), `empty` (an existing empty directory), `path` (the file as the lint project lists it) and `content`.
 * Reply keys: `exit` (lint's exit code), `reused` (an earlier run built the environment) and `served` (lint analyzed the in-memory
 * content; a reply without it must not be used).
 */
class LintBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val environments = Environments()

    @Synchronized
    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val main =
            PooledMain(
                environments = environments,
                key = request["environment"] as String,
                limit = request["limit"] as Int,
                emptyDirectory = File(request["empty"] as String),
                file = File(request["path"] as String),
                content = request["content"] as String,
            )
        val exit = main.run((request["args"] as List<*>).map { it as String }.toTypedArray())
        return mapOf("exit" to exit, "reused" to main.reused, "served" to main.served)
    }

    @Synchronized
    override fun close() {
        environments.close()
        UastEnvironment.disposeApplicationEnvironment()
    }
}

/** Compiler environments that outlive a lint run, least recently used first. */
class Environments : AutoCloseable {
    private val kept = LinkedHashMap<String, UastEnvironment>(8, 0.75f, true)

    fun find(key: String): UastEnvironment? =
        kept[key]

    /** Keeps [environment] under [key] and disposes the least recently used ones beyond [limit]. */
    fun keep(key: String, environment: UastEnvironment, limit: Int) {
        kept[key] = environment
        while (kept.size > limit) {
            val eldest = kept.entries.first()
            kept.remove(eldest.key)
            eldest.value.dispose()
        }
    }

    fun drop(key: String) {
        kept.remove(key)?.dispose()
    }

    override fun close() {
        kept.values.forEach { it.dispose() }
        kept.clear()
    }
}
