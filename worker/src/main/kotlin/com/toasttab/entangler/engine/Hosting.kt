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

package com.toasttab.entangler.engine

import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** An isolated class loader and the tool halves created inside it on first use, one for each user, which are closed with it. */
internal class Hosted<S : Any>(
    private val loader: URLClassLoader
) {
    /** How many callers are using this now. */
    val users = AtomicInteger()

    /** The count of requests when this was last asked for. */
    @Volatile
    var usedAt = 0L

    private val halves = ConcurrentHashMap<String, ToolHalf<S>>()

    /** Returns [call] applied to the tool half of [user], creating that tool half on first use. */
    fun <T> ask(user: String, call: (ToolHalf<S>) -> T): T =
        within { call(halves.computeIfAbsent(user) { create() }) }

    /** Returns [call] applied to the tool half of [user], or null when no request has created it. */
    fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): T? =
        halves[user]?.let { half -> within { call(half) } }

    fun close() {
        for (half in halves.values) {
            try {
                (half as? AutoCloseable)?.close()
            } catch (_: Exception) {
            }
        }
        loader.close()
    }

    private fun <T> within(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            return block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    /** The tool half the loader's jars name in `META-INF/services`, which takes the settings the pool is of. */
    @Suppress("UNCHECKED_CAST")
    private fun create(): ToolHalf<S> =
        ServiceLoader.load(ToolHalf::class.java, loader).first() as ToolHalf<S>
}

/**
 * Keeps one isolated class loader per analyzer classpath, each with the tool half its jars name. A loader's parent has the
 * JDK, the tool-half contract and the package of [settings], so analyzers cannot see each other or anything else of the worker.
 * The least recently used loaders beyond a limit are closed once nobody is using them.
 */
internal class Loaders<S : Any>(
    settings: Class<S>
) : ToolPool<S> {
    private val loaders = ConcurrentHashMap<String, Hosted<S>>()
    private val requests = AtomicLong()
    private val parent = SharedParent(listOf(ToolHalf::class.java.packageName, settings.packageName))

    /**
     * The loader of [classpath] under [name], which names the jars as they are now and anything the objects in the loader go on to
     * load themselves. A changed jar has a new name and so a new loader. The caller is using the loader until it calls [release].
     */
    private fun borrow(name: String, classpath: List<Path>): Hosted<S> {
        val request = requests.incrementAndGet()
        return checkNotNull(
            loaders.compute(name) { _, kept ->
                (kept ?: Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), parent)))
                    .also {
                        it.users.incrementAndGet()
                        it.usedAt = request
                    }
            }
        )
    }

    /** Ends one use of [hosted], then closes the least recently used loaders beyond the limit that nobody is using. */
    private fun release(hosted: Hosted<S>) {
        hosted.users.decrementAndGet()
        val excess = loaders.size - LOADER_LIMIT
        if (excess <= 0) {
            return
        }
        val closing = mutableListOf<Hosted<S>>()
        loaders.entries.filter { it.value.users.get() == 0 }.sortedBy { it.value.usedAt }.take(excess).forEach { (name, _) ->
            loaders.computeIfPresent(name) { _, kept -> if (kept.users.get() == 0) null.also { closing += kept } else kept }
        }
        closing.forEach { it.close() }
    }

    override fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T {
        val hosted = borrow(name, classpath)
        try {
            return hosted.ask(user, call)
        } finally {
            release(hosted)
        }
    }

    override fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T> =
        loaders.entries.sortedBy { it.value.usedAt }.mapNotNull { (name, _) ->
            val hosted = loaders.computeIfPresent(name) { _, kept -> kept.also { it.users.incrementAndGet() } } ?: return@mapNotNull null
            try {
                hosted.askCreated(user, call)
            } finally {
                release(hosted)
            }
        }
}

/**
 * The parent of an analyzer's loaders: the JDK's classes and those of the [shared] packages. What one half of an analyzer hands
 * the other must be an object of the class the other reads, so both get the classes of those packages from the worker's own loader.
 */
private class SharedParent(
    shared: List<String>
) : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader
    private val prefixes = shared.map { "$it." }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (prefixes.any { name.startsWith(it) && name.indexOf('.', it.length) < 0 }) worker.loadClass(name) else super.loadClass(name, resolve)
}

private const val LOADER_LIMIT = 2
