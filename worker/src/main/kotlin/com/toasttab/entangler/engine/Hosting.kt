package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.sha256
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

/**
 * A bridge the worker creates inside an analyzer's loader: the class [name], which answers as [protocol].
 */
internal class BridgeClass<B : Any>(
    val protocol: Class<B>,
    val name: String
)

/**
 * An isolated class loader and the long-lived objects created inside it, which are closed with it.
 *
 * @property usedAt the count of requests when this was last asked for
 */
internal class Hosted(
    val loader: URLClassLoader,
    @Volatile var usedAt: Long
) : AutoCloseable {
    /** How many callers are using this now. */
    val users = AtomicInteger()
    private val bridges = ConcurrentHashMap<String, Any>()

    /** What [call] makes of [bridge], which is created inside the loader on first use. */
    fun <B : Any, T> ask(bridge: BridgeClass<B>, call: (B) -> T): T =
        withContextLoader(loader) {
            call(bridge.protocol.cast(bridges.computeIfAbsent(bridge.name) { loader.loadClass(it).getDeclaredConstructor().newInstance() }))
        }

    override fun close() {
        for (bridge in bridges.values.filterIsInstance<AutoCloseable>()) {
            try {
                bridge.close()
            } catch (_: Exception) {
            }
        }
        loader.close()
    }
}

/**
 * Keeps one isolated class loader per analyzer classpath. Its parent has the JDK and the bridge protocol, so analyzers cannot see
 * each other or anything else of the worker. The least recently used loaders beyond the limit are closed once nobody is using
 * them.
 */
internal class Loaders(
    private val limit: Int
) {
    private val loaders = ConcurrentHashMap<String, Hosted>()
    private val requests = AtomicLong()

    /**
     * The loader of [classpath] under [name], which names the jars as they are now and anything the objects in the loader go on to
     * load themselves. A changed jar has a new name and so a new loader. The caller is using the loader until it calls [release].
     */
    fun borrow(name: String, classpath: List<Path>): Hosted {
        val request = requests.incrementAndGet()
        return loaders.compute(name) { _, kept ->
            (kept ?: Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), ProtocolParent), request))
                .also {
                    it.users.incrementAndGet()
                    it.usedAt = request
                }
        }!!
    }

    /** Ends one use of [hosted], then closes the least recently used loaders beyond the limit that nobody is using. */
    fun release(hosted: Hosted) {
        hosted.users.decrementAndGet()
        val excess = loaders.size - limit
        if (excess <= 0) {
            return
        }
        val closing = mutableListOf<Hosted>()
        loaders.entries.filter { it.value.users.get() == 0 }.sortedBy { it.value.usedAt }.take(excess).forEach { (name, _) ->
            loaders.computeIfPresent(name) { _, kept -> if (kept.users.get() == 0) null.also { closing += kept } else kept }
        }
        closing.forEach(Hosted::close)
    }

    /** What [block] makes of the loader of [classpath] under [name], which stays open while it runs. */
    inline fun <T> use(name: String, classpath: List<Path>, block: (Hosted) -> T): T {
        val hosted = borrow(name, classpath)
        try {
            return block(hosted)
        } finally {
            release(hosted)
        }
    }

    /** What [call] makes of [bridge] in each live loader, least recently used first. */
    fun <B : Any, T : Any> ask(bridge: BridgeClass<B>, call: (B) -> T): List<T> =
        loaders.entries.sortedBy { it.value.usedAt }.mapNotNull { (name, _) ->
            val hosted = loaders.computeIfPresent(name) { _, kept -> kept.also { it.users.incrementAndGet() } } ?: return@mapNotNull null
            try {
                hosted.ask(bridge, call)
            } finally {
                release(hosted)
            }
        }
}

/**
 * The parent of every analyzer's loader: the JDK's classes and the protocol's. What the worker hands a bridge must be an object
 * of the class the bridge reads, so both sides get the protocol's classes from the worker's own loader.
 */
private object ProtocolParent : ClassLoader(getPlatformClassLoader()) {
    private val worker = ProtocolParent::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.startsWith(PROTOCOL_PACKAGE)) worker.loadClass(name) else super.loadClass(name, resolve)
}

private const val PROTOCOL_PACKAGE = "com.toasttab.entangler.bridge.protocol."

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

    /** A tree for one use that holds [content] at [relPath], deleted when closed. */
    fun create(relPath: String, content: String): Shadow {
        val root = base.resolve("shadow/${ProcessHandle.current().pid()}-${counter.incrementAndGet()}")
        val file = root.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
        return Throwaway(root, file)
    }

    /**
     * What [block] makes of the tree kept for [key], with the target's content in it. Callers take turns at a tree. It outlives the
     * use: closing removes only the target, and files that are already right are left alone.
     */
    fun <T> kept(key: String, target: Target, block: (Shadow) -> T): T {
        val shadow = kept.computeIfAbsent(key) { Kept(base.resolve("shadow/${ProcessHandle.current().pid()}-${sha256(key).take(16)}"), disk) }
        return shadow.turn.withLock {
            shadow.open(target)
            shadow.use(block)
        }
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
        val turn = ReentrantLock(true)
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
