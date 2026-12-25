package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.sha256
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

/**
 * An isolated class loader and the long-lived objects created inside it, which are closed with it.
 *
 * @property usedAt the count of requests when this was last asked for
 */
internal class Hosted(
    val loader: URLClassLoader,
    @Volatile var usedAt: Long
) : AutoCloseable {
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
 * or the worker. A changed jar gets a new loader, and the least recently used loader beyond the limit is closed.
 */
internal class Loaders(
    private val limit: Int,
    private val disk: Disk
) {
    private val loaders = ConcurrentHashMap<String, Hosted>()
    private val requests = AtomicLong()

    /**
     * @param fetched jars this tool fetched, which are the same files for every worktree
     * @param built jars a worktree built, which worktrees share when their contents are equal
     */
    fun get(fetched: List<Path>, built: List<Path>): Hosted =
        get(fetched, built, "")

    /** @param beside names what the objects in the loader go on to load themselves, so that each such set gets a loader of its own */
    fun get(fetched: List<Path>, built: List<Path>, beside: String): Hosted {
        val request = requests.incrementAndGet()
        val hosted =
            loaders.computeIfAbsent("${disk.stamp(fetched)}#${disk.identity(built)}#$beside") {
                Hosted(
                    URLClassLoader(
                        (fetched + built).map {
                            it.toUri().toURL()
                        }.toTypedArray(),
                        ClassLoader.getPlatformClassLoader()
                    ),
                    request
                )
            }
        hosted.usedAt = request
        if (loaders.size > limit) {
            loaders.entries.sortedBy { it.value.usedAt }.take((loaders.size - limit).coerceAtLeast(0)).forEach { (key, eldest) ->
                if (loaders.remove(key, eldest)) {
                    eldest.close()
                }
            }
        }
        return hosted
    }

    /** Every live loader, least recently used first. */
    fun all(): List<Hosted> =
        loaders.values.sortedBy { it.usedAt }
}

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

/** A tree holding one file at its repo-relative path, so path globs and baselines match the way they do for the real file. */
internal interface Shadow : AutoCloseable {
    val root: Path
    val file: Path

    /** Puts [text] at [relPath] under the root. */
    fun write(relPath: String, text: String): Path

    /** Copies [source] to [relPath] under the root when it exists, and makes sure nothing is there when it does not. */
    fun mirror(source: Path, relPath: String): Path?
}

internal class Shadows(
    private val base: Path,
    private val disk: Disk
) {
    private val counter = AtomicLong()
    private val kept = ConcurrentHashMap<String, Kept>()

    /** A tree for one use, deleted when closed. */
    fun create(target: Target): Shadow =
        create(target.relPath, target.content)

    /** A tree for one use that holds [content] at [relPath], deleted when closed. */
    fun create(relPath: String, content: String): Shadow {
        val root = base.resolve("shadow/${ProcessHandle.current().pid()}-${counter.incrementAndGet()}")
        val file = root.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
        return Throwaway(root, file)
    }

    /**
     * The tree that belongs to [lane], with the target's content in it. It outlives the use: closing removes only the target, and
     * files that are already right are left alone. Only one job in the lane may hold it at a time.
     */
    fun kept(lane: String, target: Target): Shadow {
        val shadow = kept.computeIfAbsent(lane) { Kept(base.resolve("shadow/${ProcessHandle.current().pid()}-${sha256(lane).take(16)}"), disk) }
        shadow.open(target)
        return shadow
    }

    /** Deletes every tree an earlier worker left behind. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clear() {
        base.resolve("shadow").deleteRecursively()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private class Throwaway(
        override val root: Path,
        override val file: Path
    ) : Shadow {
        override fun write(relPath: String, text: String): Path =
            root.resolve(relPath).also {
                it.parent.createDirectories()
                it.writeText(text)
            }

        override fun mirror(source: Path, relPath: String): Path? {
            if (!Files.isRegularFile(source)) {
                return null
            }
            val copy = root.resolve(relPath)
            copy.parent.createDirectories()
            return Files.copy(source, copy)
        }

        override fun close() {
            root.deleteRecursively()
        }
    }

    private class Kept(
        override val root: Path,
        private val disk: Disk
    ) : Shadow {
        private val written = mutableMapOf<String, String>()
        private val directories = mutableSetOf<Path>()

        override lateinit var file: Path
            private set

        fun open(target: Target) {
            file = root.resolve(target.relPath)
            ensure(file.parent)
            file.writeText(target.content)
        }

        override fun write(relPath: String, text: String): Path {
            val destination = root.resolve(relPath)
            if (written[relPath] != text) {
                ensure(destination.parent)
                destination.writeText(text)
                written[relPath] = text
            }
            return destination
        }

        override fun mirror(source: Path, relPath: String): Path? {
            val destination = root.resolve(relPath)
            val stamp = disk.stamp(source)
            val known = written[relPath]
            if (!disk.exists(source)) {
                if (known != null) {
                    destination.deleteIfExists()
                    written.remove(relPath)
                }
                return null
            }
            if (known != stamp) {
                ensure(destination.parent)
                Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
                written[relPath] = stamp
            }
            return destination
        }

        override fun close() {
            file.deleteIfExists()
        }

        private fun ensure(directory: Path) {
            if (directories.add(directory)) {
                directory.createDirectories()
            }
        }
    }
}
