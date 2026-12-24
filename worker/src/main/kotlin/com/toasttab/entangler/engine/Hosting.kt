package com.toasttab.entangler.engine

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

/** An isolated class loader and the long-lived objects created inside it, which are closed with it. */
internal class Hosted(val loader: URLClassLoader) : AutoCloseable {
    private val parts = ConcurrentHashMap<String, Any>()

    /** The object named [name], created inside the loader on first use. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> part(name: String, className: String): T =
        parts.computeIfAbsent(name) { withContextLoader(loader) { loader.loadClass(className).getDeclaredConstructor().newInstance() } } as T

    override fun close() {
        for (part in parts.values.filterIsInstance<AutoCloseable>()) {
            try {
                part.close()
            } catch (_: Exception) {
            }
        }
        loader.close()
    }
}

/**
 * Keeps one isolated class loader per analyzer classpath, with the platform loader as parent so analyzers cannot see each other
 * or the worker. A changed jar gets a new loader and the old one is closed.
 */
internal class Loaders(private val limit: Int) {
    private val loaders = LinkedHashMap<String, Hosted>(4, 0.75f, true)

    @Synchronized
    fun get(classpath: List<Path>): Hosted {
        val key = stamp(*classpath.toTypedArray())
        loaders[key]?.let { return it }
        val hosted = Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()))
        loaders[key] = hosted
        while (loaders.size > limit) {
            val eldest = loaders.entries.first()
            loaders.remove(eldest.key)
            eldest.value.close()
        }
        return hosted
    }
}

internal fun jars(directory: Path): List<Path> =
    if (directory.isDirectory()) directory.listDirectoryEntries("*.jar").sorted() else emptyList()

internal inline fun <T> withContextLoader(loader: ClassLoader, block: () -> T): T {
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    thread.contextClassLoader = loader
    try {
        return block()
    } finally {
        thread.contextClassLoader = previous
    }
}

/** A throwaway tree holding one file at its repo-relative path, so path globs and baselines match the way they do for the real file. */
internal class Shadow(val root: Path, val file: Path) : AutoCloseable {
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    override fun close() {
        root.deleteRecursively()
    }
}

internal class Shadows(private val base: Path) {
    private val counter = AtomicLong()

    fun create(target: Target): Shadow {
        val root = base.resolve("shadow/${ProcessHandle.current().pid()}-${counter.incrementAndGet()}")
        val file = root.resolve(target.relPath)
        file.parent.createDirectories()
        file.writeText(target.content)
        return Shadow(root, file)
    }

    /** Copies [source] to the same relative place under [shadow] when it exists. */
    fun mirror(shadow: Shadow, worktreeRoot: Path, relPath: String): Path? {
        val source = worktreeRoot.resolve(relPath)
        if (!Files.isRegularFile(source)) {
            return null
        }
        val copy = shadow.root.resolve(relPath)
        copy.parent.createDirectories()
        Files.copy(source, copy)
        return copy
    }
}
